# Changelog

## [Unreleased]

### Fixed
- **Las casillas de extras respetan el máximo del grupo (ANDROID y WINDOWS, hz:nube0000:na4a64f4).** Si el menú dice «máximo 2», al marcar dos las demás se
  apagan; se quita una para poner otra. Bajo el nombre del grupo se lee «Hasta 2». Antes se podían marcar todas, también sin internet. Una venta ya armada se
  cobra igual. iOS: no aplica (ya respeta el máximo).
- **Si un producto no se puede eliminar, la caja dice por qué (ANDROID y WINDOWS, hz:d4ff7f2a:D1).** Con una orden de compra abierta que lo trae decía sólo «Error
  al eliminar producto»; ahora dice en qué orden viene y qué hacer, como ya pasaba con las categorías. iOS: misma ficha que el siguiente.
- **Vender a nombre de alguien dado de baja lo dice en español (ANDROID y WINDOWS, hz:nube0000:na6aaa61).** Salía un texto en inglés con claves internas. Ahora dice
  que esa persona ya no está activa en la sucursal y que elijas a otra en «Vendiendo». La venta se sigue rechazando igual. Y al cobrar en efectivo un
  importe suelto, cualquier rechazo dice su motivo en vez de «Error al registrar pago rápido (400)». iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Una cita que agendó el personal dice «Canal: El personal» (ANDROID y WINDOWS, hz:2d85d6fc:D18).** Decía «Dashboard», el nombre del panel, también si se
  había agendado en la caja. Sólo cambia la palabra. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **En una PC sin pantalla táctil, la rueda del ratón ya mueve las filas que se deslizan de lado (WINDOWS, hz:b0318b41:D12).** Mesas y personal de una reserva,
  filtros, pestañas de Cobrar y las demás: con el ratón encima, la rueda las recorre; al llegar al final sigue bajando la pantalla, como siempre. Con el dedo no
  cambia nada. iOS: no aplica (no usa rueda de ratón).
- **«Pagar después» ya no se abre sola cada vez que se regresa a «Atajos» (ANDROID y WINDOWS, hz:2d85d6fc:D14).** Tras elegir al cliente se abre una vez,
  como antes; si la cierras, se queda cerrada. iOS: no aplica (no la reabre así).
- **Dos productos iguales con extras distintos ya se distinguen al devolver, cambiar, dar cortesía, cancelar o quitar un descuento (ANDROID y WINDOWS,
  hz:2d85d6fc:D3).** Dos cafés de $60, uno con leche de avena y otro con shot extra, se leían idénticos y se podía elegir el equivocado. Ahora cada
  renglón y su ventana dicen sus extras completos en Reembolso, «Reabastecer existencias», Cambio, la hoja y la cuenta de la mesa y Más › Cuentas. En la hoja de la mesa
  necesita el SERVIDOR nuevo; con el de antes sale como hasta ahora. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Iniciar descanso» ya no pide internet (ANDROID y WINDOWS, hz:47a60776:D7).** Se guarda en la caja con la hora del toque y sube solo, como la entrada,
  la salida y el regreso. Si lo inició en una caja y regresa en otra que todavía no lo sabe, con «¿Regresas de un descanso?» marca «Terminar descanso»; el servidor
  los acomoda por su hora, sin importar cuál subió primero. El que se quedó sin regreso no le quita horas a nadie: sale en Asistencia para que lo
  corrija el gerente. Necesita el servidor nuevo, que se publica antes. iOS: ficha «Reloj checador sin internet» de `docs/proyectos/ios-por-hacer.md`.
- **El reloj checador ya no dice «Trabajando» a quien ya marcó su salida (ANDROID y WINDOWS, hz:5930cb52:D2).** Pasaba al checar sin internet, si su
  entrada ya estaba en otro aparato, si el turno se había cerrado en otro o si se perdía una respuesta: la hoja le ofrecía «Salida» otra vez. Y quien
  estaba en descanso podía salir como «Trabajando» mientras su entrada seguía por subir. Ahora una salida ya marcada cuenta siempre, y sólo para el turno
  al que pertenece, y con internet, al poner el PIN, primero sube lo guardado (a lo más 12 s) y luego pregunta el turno. Algunos de esos casos necesitan el servidor nuevo; con el de antes se quedan como estaban. iOS: en la ficha «Reloj checador sin
  internet» de `docs/proyectos/ios-por-hacer.md`.
- **Los 2×1, 3×2 y paquetes se cobran al centavo (ANDROID y WINDOWS, hz:2790c379:D4).** Dos «3 por $100» en la misma venta salían en $199.98 y, si se
  cobraba ese importe exacto, la venta quedaba debiendo $0.02. Ahora son $200.00 en Cobrar y en Mesas, con y sin internet, también al restaurar
  un carrito guardado. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **La caja le dice al servidor en qué sucursal está cada vez que renueva su sesión (ANDROID y WINDOWS, hz:4c6cc82a:D19).** A quien le quitan la sucursal
  donde tiene abierta la caja se le cierra la sesión con «Ya no tienes acceso a esta sucursal…», y a quien se cambió a otra suya, aunque haya sido sin
  internet, ya no la saca. Y si alguien entró con su PIN sin internet y su sesión no se puede abrir al volver la red, la caja se lo dice. Necesita el
  servidor nuevo; con el de antes todo sigue como estaba. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **El efectivo cobrado sin internet en una sucursal espera a alguien de esa sucursal (ANDROID y WINDOWS, hz:a50287d5:D1).** Si a la cajera se la quitaban y
  volvía a entrar en la otra, el cobro quedaba «por revisar» y ya no subía solo. Ahora se queda guardado, se ve en «Operaciones por revisar» y sube solo
  en cuanto entra quien trabaja ahí. iOS: misma ficha.
- **Un descuento con días u horas ya no se da fuera de su horario (ANDROID y WINDOWS, hz:2eb4740a:D2).** «Hora feliz» se podía poner a mano a cualquier
  hora. Ahora sale al final de «Descuentos» (toda la venta, un producto y la cuenta de una mesa), en gris, con «Fuera de horario · lun a vie, de 5:00 pm a
  7:00 pm» o «Empieza el vie 2 de enero», con y sin internet; el que ya terminó no sale. Con la lista abierta, la fila se prende o se apaga sola
  sin moverse de lugar. El que ya estaba puesto se queda, se cobra igual y se puede quitar. Las sugerencias de venta tampoco lo ofrecen fuera de su
  hora. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Girar la tablet ya no borra lo que se iba tecleando (ANDROID, hz:254955fc:D1).** La pantalla ya no se rehace al girar, sólo se reacomoda:
  se conservan el efectivo y los importes tecleados, lo que estaba abierto y la cuenta apartada sin red. En un teléfono, al pasar a la vista ancha,
  algo de lo abierto todavía puede cerrarse. iOS: no aplica.
- **Girar la tablet a medio cobro ya no saca de «Cuentas» ni traba la tarjeta de regalo (ANDROID, hz:f240839f:D17).** En «Más › Cuentas» girar
  regresaba al menú. Y al cobrar una cuenta, también la de una cita, «Pagar con saldo» contestaba «No se pudo preparar el cobro» hasta cerrar el
  cobro y abrirlo otra vez. iOS: no aplica (en el iPad girar no rehace la pantalla).
- **Girar la tablet ya no cierra las demás pantallas de «Más» (ANDROID y WINDOWS, hz:ddb06eb6:D6).** Informes, Presupuestos, Catálogo, Atención al cliente, Pantalla de cocina, Servicio y entregas, Entregas por área, Mermas por subir y la hoja de cambiar de modo se cerraban y quedaba «Más». Ahora la pantalla sigue abierta (lo elegido dentro puede volver al principio, como al abrirla); al cambiar de pestaña se comportan como «Caja». iOS: no aplica (en iOS girar no vuelve a armar la pantalla).
- **Girar la tablet ya no cierra «Cierre del día» (ANDROID y WINDOWS, hz:ddb06eb6:D5).** Al girar, la pantalla se cerraba y quedaba «Más». Ahora sigue donde estaba, también en un teléfono. Al cambiar de pestaña se comporta como «Caja». iOS: no aplica (en iOS girar no vuelve a armar la pantalla).
- **El cobro de una mesa ya no puede quedarse sin su cuenta (ANDROID y WINDOWS, hz:f240839f:D18).** Al volver de «Cobrar» a «Mesas» y tocar «Pagar»
  antes de medio segundo, el dinero entraba como venta suelta y la mesa seguía debiendo. Ahora entra a su cuenta; si la mesa se cerró antes de empezar,
  el cobro no abre y dice «Esta cuenta ya se cerró». Y lo que se cobra en «Cobrar» nunca se lo lleva una mesa, ni
  «Pagar» termina en otra cuenta de la misma mesa. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Cobrar una cuenta desde «Más › Cuentas» justo después de cobrar una mesa ya no manda el dinero a la mesa (ANDROID y WINDOWS, hz:f240839f:D15).**
  Con internet lento, la mesa tarda unos segundos en soltarse; si en ese momento se cobraba otra cuenta, la caja apuntaba a la de la mesa:
  salía «Error en el pago» y la elegida seguía debiendo. Ahora siempre se cobra la que se eligió, y una venta dividida conserva su cuenta. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Una cuenta ya no sale pagada con la tarjeta de otra (ANDROID y WINDOWS, hz:f240839f:D15).** Si se salía de un cobro con tarjeta sin esperar
  a la terminal y ésta lo confirmaba con otra cuenta en pantalla, al cancelar la segunda antes de mandarla la caja la daba por pagada con el
  dinero de la primera. El dinero siempre quedó en la primera; ahora «Cancelar» sólo toca la tarjeta que mandó esa venta, también con dos
  terminales a la vez.
- **Al editar una reserva ya no se puede elegir a otro cliente, porque no se guardaba (ANDROID y WINDOWS, hz:01434b10:D5).** La tableta dejaba elegirlo y
  decía «¡Reserva actualizada!», pero la reserva seguía a nombre del de antes. Ahora «Cliente» queda fijo y dice «Para cambiar de cliente, cancela esta
  cita y agenda otra», como en Square. Los datos de un invitado sí se corrigen ahí. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Abrir cajón» sin cobrar nada ya pide permiso y queda registrado (ANDROID y WINDOWS, hz:e255fb63:D1).** Antes lo abría cualquiera y nadie se enteraba.
  Ahora lo abren cajeros, gerentes, administradores y dueños; al mesero le pide el PIN de alguien con permiso, y el dueño ve en el panel quién lo
  tocó, a qué hora y quién lo autorizó. Sin internet, quien tiene permiso lo abre igual y el registro sube después. El cobro en efectivo no cambia. En «Configurar
  impresora», el aviso de «Abrir cajón de dinero» ya se ve sin deslizar. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Picar de más en la ficha de una cita ya no devuelve dinero, no cancela y no deja la caja en blanco (ANDROID y WINDOWS, hz:0e9fdf20:D4).** Con la red
  lenta, si seguían picando, «Le cobramos todo», «No se presentó», «Deshacer llegada» o «Cancelar reserva» salían debajo del dedo y se confirmaban solas.
  Ahora su botón se prende cuando pasa un segundo sin tocar nada, también si falló, volvió el internet, cambió lo que dice la ventana, se escribe
  el motivo o se movió el botón al esconder el teclado. Y «Cancelar», «Reagendar» y la ✕ abren o cierran una sola pantalla: antes se encimaban varias y a veces la caja quedaba en blanco. iOS: ficha
  en `docs/proyectos/ios-por-hacer.md`.
- **Una cita de un servicio sin duración propia dura lo que dicen los Ajustes (ANDROID y WINDOWS, hz:c4dc4b15:D3 y D4).** «Crear cita» la apartaba
  de 60 minutos aunque «Duración predeterminada» dijera otra cosa. Ahora se ve y se guarda con la de los Ajustes. Se toma al elegir el servicio: si el
  dueño la cambia con la cita abierta, se elige otra vez el servicio. Con mala conexión, la pantalla ya no se congela mientras baja la lista de
  productos. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Editar clase» ya guarda cuando quitas al personal o borras las notas (ANDROID y WINDOWS, hz:01434b10:D1).** Al elegir «Cualquiera» o vaciar «Notas
  internas» decía «¡Clase actualizada!», pero al volver a abrir seguían los de antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Caja abierta: quien cuenta a ciegas ve cada venta en efectivo, sin su importe (ANDROID y WINDOWS, hz:99e19f75:D28).** En «Movimientos» le salían
  las entradas, los retiros y los reembolsos, pero ninguna venta: si cobraba, se reembolsaba y volvía a cobrar, sólo veía el reembolso y parecía que
  el cobro nuevo se había perdido. Ahora la venta sale con su hora y el nombre de quien cobró (o del vendedor), y en lugar del importe dice «Se revela al cerrar la caja». El efectivo
  esperado y los totales siguen ocultos. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Más › Caja ya no dice «No hay caja abierta» mientras pregunta (ANDROID y WINDOWS, hz:ddb06eb6:D3).** Si la caja la abrió otro aparato y el internet
  iba lento, ofrecía «Abrir caja» hasta tener la respuesta del SERVIDOR y todo el historial. Ahora dice «Cargando la caja…» y la enseña en cuanto
  sabe de ella; si en 5 s no hay respuesta, o no hay conexión, se puede abrir como siempre. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Al inscribir a mano, un toque de más ya no aparta otro lugar ni gasta otra clase del paquete (ANDROID y WINDOWS, hz:0e9fdf20:D22).** Con la red lenta,
  si seguían picando «+», la ventana «… ya estaba en esta clase» salía debajo del dedo: en un teléfono se tocaba sola en «Agregar otro lugar» y en una
  tableta se cerraba sin leerse. Ahora no hace caso a ningún toque hasta que pasa un segundo quieta, y ya no se cierra tocando afuera. Tampoco
  quita a otra persona: «Inscribir y cobrar» queda encima del bote de basura de la lista, y «¿Quitar a…?» se confirmaba sola. Ni marca
  que otra persona sí llegó: «Sí, llegó» también espera un segundo. Ni
  cancela la clase; y sólo hay una pregunta abierta a la vez. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **En una clase, picar de más en «Agregar asistente» o «Editar» ya no elige nada solo (ANDROID y WINDOWS, hz:01434b10:D2).** La hoja salía debajo del
  dedo y esos toques apagaban «Usar su paquete», subían «Lugares» o cerraban la hoja; en «Editar» guardaban y cerraban sin cambios. Ahora se abren
  cuando pasan 0.4 segundos sin toques (el botón gira o se pone gris mientras tanto) y, ya abiertas, «Usar su paquete» y «Lugares» cuentan desde el primer toque.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Al editar la reserva de un invitado, borrar su teléfono o su correo ya se guarda (ANDROID y WINDOWS, hz:01434b10:D4).** Decía «actualizada», pero el
  dato seguía ahí y los avisos le podían llegar a ese número o correo. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Cancelar reserva» dice por qué ya no se puede (ANDROID y WINDOWS, hz:0e9fdf20:D4).** Si el cliente ya llegó, o alguien ya la canceló, el botón
  salía apagado sin explicación. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Al quitar a dos personas seguidas de una clase, la segunda también dice «¡Asistente eliminado!» (ANDROID y WINDOWS, hz:0e9fdf20:D4).** Antes sólo
  salía con la primera. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Ajustes del calendario» ya enseña las citas canceladas, terminadas y «No se presentó» al prenderlas (ANDROID y WINDOWS, hz:0e9fdf20:D4).** Esos
  interruptores no cambiaban nada: el SERVIDOR sólo mandaba las pendientes, las confirmadas y las que ya llegaron. De fábrica
  el calendario se ve igual. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Mesas: lo que ya tocaste no se pierde al salir de la mesa (ANDROID y WINDOWS, hz:dcc82294:D6).** Con el internet lento, si el mesero movía,
  asignaba, juntaba, dividía por puesto o cancelaba una cuenta, le daba cortesía o un descuento, o cambiaba su nombre, comensales, tipo o cliente, y
  tocaba «Mesas» antes de que terminara, el cambio se perdía sin decir nada. Ahora termina de enviarse y, si falla la conexión, queda guardado y sube
  solo, una vez. En el plano sale «Mesa 5: Se aplicará al sincronizar» o por qué no se pudo; ese aviso espera hasta que alguien lo lee, aunque la mesa se
  cierre, lo tape otro mensaje, cambies de cuenta o entre otra persona, y no se repite. Volver a tocar lo mismo mientras espera dice «Ese cambio
  todavía se está guardando. Espera un momento.». Y si ya estás en otra pestaña cuando termina, ya no te quita la pantalla que estás viendo. Si
  cancelas, asignas, das cortesía o juntas varias cuentas y fallan por razones distintas, las dice todas, cada una con su mesa; y si a la mitad entra otra
  persona con su PIN, lo que falta no se hace a su nombre: dice «Mesa 5: Entró otra persona antes de este cambio: no se hizo.». Los avisos rojos y
  grises de toda la app ya no se van mientras está en segundo plano o minimizada: al volver los alcanzas a leer. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Caja: la venta en efectivo cobrada sin internet conserva su hora en «Movimientos» (ANDROID y WINDOWS, hz:ddb06eb6:D2).** Al volver la red, el
  renglón cambiaba a la hora en que subió y varias ventas quedaban todas con la misma. Ahora cada una sigue con la hora en que se cobró y en su orden,
  también tras cerrar y abrir la app; si se cobró otro día, dice el día («26 dic, 23:50»). Si no se sabe la hora, sale la de llegada, como antes. El
  corte y el efectivo esperado no cambian. Tras un «Reintentar» dice la hora del primer intento, y la forma de pago que abre el cajón y la mesa cobrada
  sin internet dicen la misma antes y después de subir. Las ventas de otros aparatos necesitan el SERVIDOR que ya manda `horaDelCobro`; con uno anterior
  salen con la de llegada, como antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Ya se puede alargar o acortar una sola cita al reagendar (ANDROID y WINDOWS, hz:4088e050:D3).** En un negocio que agenda por profesionista el
  «Fin» salía apagado. Ahora se elige, el SERVIDOR revisa que la profesionista esté libre y el precio no cambia. Necesita el SERVIDOR que ya
  recibe la duración: con uno anterior, la cita conserva la suya. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Si otra persona ya había movido la reserva, reagendar no la regresa (ANDROID y WINDOWS, hz:4088e050:D6).** Con la hoja o el calendario
  atrasados se guardaba encima sin avisar. Ahora dice «Ya la habían movido: ahora es…», no guarda nada y enseña el horario de hoy. También al
  arrastrarla. Pasar una cita a otro día en la vista de Semana conserva lo que dura el día en que cambia el reloj. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Esc cierra «Clientes» en Mesas, en Cobrar y al terminar la venta (WINDOWS, hz:f240839f:D13).** Sólo cerraba con la X. Cierra nada más «Clientes»: el
  «Buscar» que quede atrás sigue ahí, y con «Crear cliente» encima Esc no hace nada, para no perder lo escrito. Al vender una tarjeta de regalo se cierra con la X,
  como hoy. iOS: no aplica (es una tecla de la PC).
- **Una venta con sólo «Otro importe» ya se puede dejar en «Pagar después» y usar puntos (ANDROID y WINDOWS, hz:f240839f:D14 y D12).** Contestaba en rojo
  «No hay productos válidos para crear la orden»; el freno era de la app, el SERVIDOR siempre aceptó esa cuenta. Un importe tan grande que no cabe en la
  caja no se deja: lo dice. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Cobrar» ya no pone la cuenta de una mesa que se quedó a medio cobrar (ANDROID y WINDOWS, hz:f240839f:D14).** Al tocar «Venta nueva» antes de que
  la mesa se liberara, «Cobrar» enseñaba «Cuenta Mesa N», muchas veces ya pagada, y vaciaba la venta que hubiera ahí. Se podía cobrar otra vez, guardar o
  dejar para después. Ahora la mesa regresa a «Mesas» y ahí se lee su saldo. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Pagar después»: si se perdió la respuesta, ya no se confirma a nombre de otro cliente (ANDROID y WINDOWS, hz:f240839f:D14).** Al cambiar de cliente y
  reintentar decía «enviada», pero la cuenta estaba a nombre del primero. Ahora dice de quién es y su folio. Lo compara el
  SERVIDOR (`otherCustomer`), también si rechazó el reenvío; con uno anterior sigue como hoy. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **La caja ya no se bloquea mientras se usa una ventana (ANDROID y WINDOWS, hz:f240839f:D11).** Un aviso, un menú, el «+» del calendario, «Reprogramar cita»,
  «¿Por qué lo rechazas?» y las comandas recientes son otra ventana, y lo que se tocaba ahí no llegaba al reloj del bloqueo: salía el PIN con la persona
  usándola. Ahora cuenta como usar la caja; si nadie la toca, se bloquea a su hora. En la tableta también cuentan las letras del teclado de la pantalla,
  ahí y en el resto de la app: antes salía el PIN a media frase. En la PC, el teclado táctil completo, con «123» y «⇧». También leer un «No salió la comanda» y elegir fechas en Informes, que en la tableta ahora
  abre el mismo calendario que las citas. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Los demás buscadores ya no distinguen acentos (ANDROID y WINDOWS, hz:f240839f:D10).** En Promociones, Catálogo, el servicio de una cita, existencias,
  conteos, etiquetas, transferencias y compras (artículo, proveedor y lista), «cafe» no encontraba «Café…». Ahora sí, con o sin internet; los códigos se
  comparan igual que antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **La reserva de una clase ya no ofrece «Reagendar» (ANDROID y WINDOWS, hz:4088e050:D4).** Siempre se rechazaba: una clase se cambia por otra desde el
  panel. La ficha y «Editar» lo dicen, y en «Editar» su «Servicio» sale apagado. Las citas conservan su botón. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Al apuntar una reserva, cada mesa dice para cuántas personas es y si está ocupada (ANDROID y WINDOWS, hz:dfe25992:D27).** Salían todas iguales y
  RECEPCIÓN se enteraba al guardar. Ahora primero van las libres donde cabe el grupo y al final, en gris, las que otra reserva necesita a esa hora
  («Mesa 5 · Ocupada»), que se pueden elegir con aviso. Sin red lo dice y no marca ninguna. «Editar» manda sólo lo que cambió: ya no regresa la mesa
  que otra persona puso mientras tanto; si se pierde la respuesta lo dice y vuelve a leer la reserva
  antes de dejar guardar otra vez. Mientras guarda ya no se sale con la barra de abajo.
  Necesita el SERVIDOR con `reserved-tables`; con uno anterior dice que no sabe cuáles están ocupadas. iOS:
  anotado (`hz:b0318b41:D2`).
- **Un restaurante sin servicios ya puede apuntar una reserva (ANDROID y WINDOWS, hz:b0318b41:D1).** «Crear» y «Guardar» se quedaban en gris sin decir
  por qué, también en las que entraron en línea. En los giros de mesa el servicio es opcional. iOS: anotado (`hz:b0318b41:D3`).
- **En restaurantes, bares y cafeterías la ficha y «Reprogramar» dicen «reserva», no «cita» (ANDROID y WINDOWS, hz:b0318b41:D4).** iOS: anotado
  (`hz:b0318b41:D10`).
- **«Reagendar» abre con la fecha, la hora y la duración de la reserva (ANDROID y WINDOWS, hz:b0318b41:D5).** Abría hoy de 10:00 a 11:00, y tocar
  «Continuar» movía y acortaba la reserva. Al mover el inicio se mueve el fin, y dice cuando termina al día siguiente. iOS: anotado (`hz:b0318b41:D10`).
- **Con la llegada marcada ya no sale «Editar» (ANDROID y WINDOWS, hz:b0318b41:D6).** Dejaba escribir y «Guardar» siempre se rechazaba. iOS: anotado
  (`hz:b0318b41:D10`).
- **Al apuntar una reserva, si los clientes no cargaron lo dice (ANDROID y WINDOWS, hz:b0318b41:D7).** Decía «No hay clientes registrados», y se
  podía dar de alta otra vez a quien ya estaba. Ahora dice «No pudimos cargar los clientes.» con «Reintentar», y los pide solo al abrir la lista.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Reagendar» ya no ofrece cambiar el «Fin» donde no se puede (ANDROID y WINDOWS, hz:b0318b41:D8).** En un negocio que agenda por profesionista
  la cita conserva su duración: el «Fin» se aceptaba y no pasaba nada. Ahora sale apagado y dice cuánto dura. La confirmación enseña de qué hora a
  qué hora, y «Continuar» se apaga si pasa de lo que se puede apartar.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **En los negocios de comida y bebida el aviso de anticipo en Cobrar dice «reserva», no «cita» (ANDROID y WINDOWS, hz:b0318b41:D9).** Y al prender
  las reservas, la pantalla ya no habla de «citas» en ningún negocio: «Permite recibir reservas.». iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Esc cierra «Buscar» en Mesas, y F3 funciona con el carrito abierto en la ventana angosta (WINDOWS, hz:f240839f:D8).** En Mesas, Esc no hacía nada:
  ahora cierra «Buscar» como la flecha «←» y se queda en la mesa; con el cobro o una hoja encima, no toca «Buscar». Con la ventana angosta, F3 abría
  «Buscar» detrás del carrito y parecía que no servía: ahora cierra el carrito, como F12. iOS: no aplica (son teclas de la PC).
- **La caja ya no se bloquea mientras se usa la cuenta de «Usar puntos» (ANDROID y WINDOWS, hz:f240839f:D6).** Esa cuenta es otra ventana y lo que se
  tocaba ahí no llegaba al reloj del bloqueo: con el bloqueo a 1 minuto, salía el PIN a media venta. Ahora tocar, deslizar o teclear en ella cuenta
  como usar la caja; si nadie la toca, la caja se bloquea a su hora. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Buscar» ya no distingue acentos (ANDROID y WINDOWS, hz:f240839f:D7).** Con «cafe» no salía «Café Americano» y la caja ofrecía «Crear producto»,
  así que se podía crear repetido. Ahora «cafe», «CAFE» y «café» encuentran lo mismo en Cobrar, en Mesas y en «Cambio»; los códigos se comparan igual
  que antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Con «Buscar» abierto en Cobrar, F3 regresa el cursor sin borrar lo escrito (WINDOWS, hz:f240839f:D5).** Un clic en el carrito (por ejemplo, en
  «Agregar descuento») se llevaba el cursor: al volver ya no se podía escribir y F3 no hacía nada. Con el cobro, un panel o una hoja encima, F3 sigue
  sin hacer nada. iOS: no aplica (es una tecla de la PC).
- **La pantalla del PIN ya no se puede quitar de encima de la caja (WINDOWS, hz:f240839f:D3).** Con la caja bloqueada, Win+M y un clic en la barra
  de tareas regresaban sólo la caja: se veía la venta y el mouse servía sin PIN. Ahora el candado va pegado a la caja: se minimiza, se mueve y regresa
  con ella. Y si lo mandan solo al otro monitor, la caja se tapa por dentro: no se ve ni se toca la venta. iOS: no aplica (es la ventana del candado de la PC).
- **Si la caja se bloquea mientras usas otro programa, el candado ya no lo tapa (WINDOWS, hz:f240839f:D4).** Salía encima, y lo que se tecleaba caía
  donde no era: en el PIN, o el PIN a la vista en el otro programa. Ahora se queda sobre la caja, detrás de lo que estás usando, y al volver a la
  caja el PIN se teclea sin dar clic. iOS: no aplica (es la ventana del candado de la PC).
- **Caja: si el servidor no acepta el cierre, el corte lo dice (ANDROID y WINDOWS, hz:ae1ef5f1:D6).** Con internet, el corte y su papel decían «Sin
  conexión… al volver la conexión se calcula sola», y ya no se iba a calcular. Ahora dicen que el servidor no lo aceptó, que la caja sigue abierta y
  que hay que tocar «Ya lo vi» en Caja para volver a cerrarla. También cuando el «no» llega con el corte ya en pantalla. Si después la cerró otro
  aparato, sale el corte del servidor. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Caja: el corte de una caja que nunca quedó registrada lo dice (ANDROID y WINDOWS, hz:ae1ef5f1:D7).** Pasa al abrir y cerrar sin internet cuando
  otro aparato ya tenía abierta la caja del negocio. Ya con internet, el corte decía «Sin conexión… se calcula sola» y, tras «Ya lo vi», «Faltante»
  en rojo como si estuviera firmado. Ahora dice que esa caja nunca quedó registrada, que sus ventas en efectivo van a la que ya estaba abierta y que
  ese corte sólo está en ese aparato; también en el Historial y en el papel. Ya no enseña ventas, entradas, retiros,
  efectivo esperado ni diferencia. Con «Dejar fondo» ya no culpa al servidor. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Caja › Historial: una caja abierta sin internet que se archivó ya no enseña un código (ANDROID y WINDOWS, hz:ae1ef5f1:D8).** Decía «Fusionada con
  la caja del server» y su id. Ahora dice «El negocio ya tenía otra caja abierta». Las que ya estaban guardadas conservan el texto anterior.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Tras quitar el candado con el PIN, el teclado responde sin dar un clic (WINDOWS, hz:f240839f:D2).** F3, F12, Tab y lo que se tecleaba no hacían
  nada hasta tocar la caja con el mouse. Ahora se sigue donde estaba, también a media búsqueda. Lo mismo al volver de otro programa con la pantalla
  bloqueada: el PIN ya se teclea sin dar clic. Y si al quitarse el candado la persona ya está en otro
  programa, la caja no se le pone encima. iOS: no aplica (es la ventana del candado de la PC).
- **Con Tab ya se nota qué botón está elegido (WINDOWS, hz:24d26862:D7).** Lo elegido sólo cambiaba a un gris casi igual, y en «modo rápido» a nada:
  Enter podía apretar otro botón. Ahora lleva un borde alrededor, en todas las pantallas, ventanas y menús. Sale al moverse con Tab; con el mouse,
  el dedo o al escribir se quita. Y con un panel abierto (el detalle de un artículo, la ficha de un producto, clientes) Tab se queda en él: antes
  llegaba a los botones de atrás y Enter podía quitar un producto que no se veía. Si la pistola abre otro panel debajo, o el cobro se abre encima,
  las teclas son siempre del que se ve arriba. «¿Algo más?» espera a que se cierre el panel y no deja elegir con Tab lo que tapa. En la tableta no
  cambia nada.
- **La franja «1 operación necesita revisión» abre la lista donde sí está (ANDROID y WINDOWS, hz:0555ee15:D35).** Con un avance de cocina, un
  descuento, una unión de cuentas o una cita por revisar decía «Ver ventas» y abría «Pendientes · 0». Ahora dice «Revisar» y abre «Operaciones por
  revisar». Con puros cobros sigue igual. Ahí mismo, un motivo ya no sale repetido en dos renglones. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Caja: la rueda del mouse ya no baja «Abrir caja» mientras abre (WINDOWS, hz:ae1ef5f1:D5).** La hoja se corría y tapaba el botón; ahora se
  queda en su lugar, como «Cerrar caja» y «Retiro». iOS: no aplica (no hay rueda del mouse).
- **Caja: el teclado ya no tapa «Confirmar» ni el motivo cuando un retiro no se registra (ANDROID, hz:ae1ef5f1:D4).** En una tableta acostada, la hoja
  de «Retiro» y «Entrada» ahora se desliza hasta el botón con el teclado arriba. Al tocar «Confirmar» el teclado se baja solo, y si no se registró,
  el motivo en rojo queda a la vista con lo escrito intacto. «Abrir caja» también baja el teclado al confirmar. iOS: ficha anotada.
- **«Crear clase»: ya se puede escoger cualquier hora (ANDROID y WINDOWS, hz:94a235df:D23).** Sólo había botones en punto, de 06:00 a 22:00:
  una clase a las 7:30 o a las 5:00 no se podía crear desde el punto de venta. Al final de los botones va «Otra hora», que abre el mismo reloj de
  «Reagendar»; la hora elegida queda marcada ahí. Y el calendario ya pinta lo que empieza antes de las 06:00 (antes no salía). iOS: no aplica (su «Crear clase» ya deja escoger la hora libre).
- **Calendario: el «+» ya propone la siguiente hora en punto (ANDROID y WINDOWS, hz:94a235df:D21).** «Crear cita» y «Crear clase» salían con la hora
  de ese minuto, y al tocar «Crear» un poco después se rechazaba por «pasada». A las 20:50 ahora proponen las 21:00; después de las 23:00, las
  00:00 del día siguiente. Tocar un horario del calendario sigue poniendo ése. Y una clase que termina a medianoche o después ya se puede crear.
  iOS: no aplica (sus «Crear cita» y «Crear clase» ya proponen una hora más tarde).
- **Artículos: los formularios ya no se cierran mientras guardan (ANDROID y WINDOWS, hz:94a235df:D20).** Producto, categoría, cupón, paquete,
  descuento, grupo de modificadores, modificador y opción se podían cerrar con la ✕ o «Atrás» a medio envío; si fallaba, lo capturado se perdía.
  Ahora la ✕ se apaga, el botón dice «Guardando…» y se cierra solo al terminar; si falla, se queda con lo escrito y el motivo. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Avisos de cocina: dos toques en «Entendido» ya no cierran el aviso de otro pedido (ANDROID y WINDOWS, hz:76b70307:D1).** Con dos pedidos que no
  salieron en la impresora, repetir el toque cerraba también el segundo sin que nadie lo leyera, y «Reimprimir» podía mandar el que no era. Vale para la
  franja de pedidos en línea y la de Rappi y Uber, también cuando una sube al lugar de otra. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Pedidos en línea: repetir un toque ya no cobra ni contesta por otro pedido (ANDROID y WINDOWS, hz:24d26862:D5).** Dos toques en «Abrir y cobrar» abrían también el pedido que subía a ese lugar, y le cobraban la tarjeta a otra persona. «Cobrar» de «Por pagar» y de Rappi abría igual el cobro del que subía. Ahora esos botones, y los de las preguntas («Preparar ya», minutos, motivos, «Sí, cancelar» y el total nuevo), cuentan tras medio segundo sin toques desde que se ven o se mueven; también si se quita un aviso o cualquier ventana, como «No tienes permiso» o el PIN del gerente. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«El cliente» en lugar de «la clienta» en pedidos en línea, Cambio y pendientes por revisar (ANDROID y WINDOWS, hz:24d26862:D2).** Los avisos sirven igual para una cafetería, una tienda o un estudio. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Por entregar: un pedido pagado otro día dice qué día (ANDROID y WINDOWS, hz:24d26862:D3).** «Pagado el 23 dic a las 18:40»; antes sólo la hora, como si fuera de hoy. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Cuentas: el producto que Uber retiró de un pedido ya se distingue y no se vuelve a mandar a cocina (ANDROID y WINDOWS, hz:4e5813dd:D2).** Salía
  como uno normal, y «Reimprimir comanda» lo pedía otra vez. Ahora sale tachado con «Retirado por la app», como en Ventas, y la reimpresión no lo
  lleva: antes de imprimir un pedido de app se vuelve a leer, por si cambió con la cuenta abierta. Los importes no cambian. Necesita el SERVIDOR nuevo; con uno viejo se ve como antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Un cobro guardado sin internet llega al disco antes de que la caja diga que quedó guardado (ANDROID y WINDOWS, hz:f04f51bf:D3).** Si se iba
  la luz o apagaban la tableta a la fuerza en los segundos siguientes, ese cobro se podía borrar. Ahora la base espera al disco en cada guardado
  (cobros, movimientos de caja y lo pendiente de subir). Lo guardado de la mesa también: una ronda ya mandada a cocina no vuelve a salir «Sin
  mandar» tras el corte, así que no se manda dos veces. Cerrar la app o reiniciar normal nunca perdió nada. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **En Gratis y Pro, «Inventario › Traslados» ya sólo enseña el aviso del plan (ANDROID y WINDOWS, hz:1e91f553:D5).** Encima se abría «No se
  pudo completar» con un texto en inglés. Sin el plan, la pantalla ya no pide la lista al SERVIDOR; con el plan sigue igual.
- **Reembolso por importe: «1,500» ya son mil quinientos pesos (ANDROID y WINDOWS, hz:bbceb700:D14).** Con la coma de miles se leía $1.50: el botón lo
  decía, pero quien tocaba sin leerlo devolvía de menos. «12,50» sigue siendo $12.50. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Ventas: el producto que la app de reparto retiró y el que se regaló ya se distinguen (ANDROID y WINDOWS, hz:14c40593:D19, D21).** Lo retirado de
  un pedido de app sale tachado con «Retirado por la app», también en el ticket reimpreso. Lo regalado en Mostrador, en la terminal o dentro de un
  combo dice «Cortesía», como lo de Mesas; una venta en $0 por puntos o por un descuento del 100 % ya no lo dice. Los importes no cambian. Necesita
  el SERVIDOR nuevo; con uno viejo se ve como antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Ventas: el detalle de una venta enseña su descuento y su cargo por servicio (ANDROID y WINDOWS, hz:14c40593:D15).** Decía «Subtotal» y
  «Total» con lo cobrado, y los productos no sumaban. Ahora salen «Subtotal», cada descuento con su nombre, «Cargo por servicio», «IVA agregado» y
  «Propina», como en el ticket. Una parte de una cuenta, una devolución o un desglose que no sume el «Total» se ven como antes. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Más › Caja ya no se congela con miles de movimientos ni dice «Efectivo esperado $0.00» mientras carga (ANDROID y WINDOWS, hz:14c40593:D16).** Se
  dibujaban todos los movimientos de golpe, y la caja salía antes de saber cuánto debía haber. Ahora sólo se dibujan los que caben en la pantalla, y
  hasta tener la caja completa dice «Cargando la caja…». Los importes y el orden son los mismos. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Caja: el retiro de efectivo ya no se queda en «Registrando…» medio minuto (ANDROID y WINDOWS, hz:ae1ef5f1:D1).** Con WiFi pero sin respuesta
  de Avoqado, la hoja tardaba unos 35 segundos y la cajera no sabía si había quedado. Ahora contesta en 8 segundos como máximo: «Retiro registrado. Se
  subirá al servidor cuando vuelva la conexión.», y sube solo, una vez. El aviso tampoco espera a que salga el papel. Con internet bueno o lento sigue
  igual, y si Avoqado no lo acepta a tiempo se dice por qué y no queda registrado. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Caja: cerrar la caja ya no se queda en «Guardando el cierre…» medio minuto (ANDROID y WINDOWS, hz:ae1ef5f1:D3).** Con WiFi pero sin respuesta de
  Avoqado, la hoja tardaba unos 30 segundos, o más si había un retiro por subir. Ahora sale el corte en 8 segundos como máximo, con «Diferencia por
  confirmar», igual que sin internet: la caja ya quedó cerrada en el aparato y el cierre sube solo, una vez. Cuando Avoqado contesta, la diferencia se
  confirma en ese mismo corte; si no aceptó el cierre o ya la había cerrado otro aparato, dice «No retires nada…». Abrir la caja siguiente tampoco
  espera más de 8 segundos. Con internet bueno o lento sigue igual. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Al cobrar una clase desde el Calendario, la venta ya sale a nombre de la clienta (ANDROID y WINDOWS, hz:2c557f40:D1).** Con «Inscribir y cobrar»
  (o «Cobrar» en «<nombre> ya tiene su lugar») la clase llegaba a la caja con «Agregar cliente» vacío: si nadie la buscaba otra vez, se perdían sus
  sellos, sus puntos y su descuento. Ahora llega puesta, con su descuento si el puesto puede aplicarlo; si no, sale el aviso de siempre para pedir
  autorización. También en «Clase pendiente de cobrar» y sin internet. No cambia a la clienta que la venta ya traía, y si se quita la clase, ella
  también se va, aunque quede otra cosa en el carrito. Si el carrito ya traía una membresía sin cliente, no se pone sola y
  «Cobrar» sigue preguntando de quién es. Una invitada sin
  ficha sigue igual. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Al inscribir a mano a alguien en una clase se usa su paquete, y si no tiene se dice (ANDROID y WINDOWS, hz:99e19f75:D3).** Antes se apartaba el
  lugar sin descontar nada y sin avisar. Ahora dice «Se usó 1 clase de «8 clases»: le quedan 4.» o, si su paquete no la cubre, por qué, con «Cobrar» a
  la mano. Pregunta antes de contar dos veces la misma clase, no deja salir mientras inscribe y, si no llega la respuesta, «Intentar otra vez» no
  repite el lugar ni el descuento; si todavía no hay internet, la ventana se queda y lo dice. «Usar su paquete» se puede apagar. Necesita el SERVIDOR con hz:99e19f75:D3. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Si el servidor falla a medias, la caja ya no pide todo una y otra vez ni parpadea «Sin conexión» (ANDROID y WINDOWS, hz:2ff61ccf:D4).** Con unas
  consultas fallando y otras contestando bien, la conexión se daba por caída y por recuperada varias veces por segundo, y en cada vuelta las
  pantallas y las colas pedían lo suyo otra vez (medido: 70 peticiones en unos 7 segundos). Ahora, recién vuelta la conexión, un error del
  servidor no la da por caída hasta que pasan 10 segundos; ahí se comprueba y lo guardado se vuelve a mandar. Si nadie contesta, «Sin conexión»
  sale al momento, como antes. iOS: le toca lo mismo, va después.
- **Cuatro pantallas ya no se cierran a medio guardar (ANDROID y WINDOWS, hz:94a235df:D15).** «Nueva transferencia», «Recibir mercancía»,
  «Cancelar reserva» y «Crear clase» se podían cerrar con el envío en camino (✕, tocar fuera, arrastrar, «Atrás» o Esc): lo hecho no se veía y, si
  fallaba, el motivo se podía perder. Ahora esperan a la respuesta y después se cierran como siempre. En «Cancelar reserva» el motivo y el botón
  quedan a la vista con el teclado abierto, y en «Crear clase» el motivo sale arriba, junto a «Crear», en vez de un aviso que se iba solo.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Crear cliente» al hacer una cita ya cierra también la lista (ANDROID y WINDOWS, hz:94a235df:D17).** El cliente quedaba creado y elegido, pero la
  lista «Cliente» seguía abierta y había que cerrarla con la ✕. Ahora se cierra sola, como al tocar un cliente. Si el alta falla, no se cierra nada.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Dejar de esperar una consulta ya no pone a la caja en «Sin conexión» (ANDROID y WINDOWS, hz:2ff61ccf:D6).** Al volver a teclear en «Buscar
  folio o nombre» de Por pagar, cambiar o quitar un premio mientras decía «Calculando el premio…» o salir de tarjetas de regalo a media consulta,
  la app cancelaba lo que ya no necesitaba y lo tomaba como que el servidor no contestaba: salía «Sin conexión» un momento y las pantallas pedían
  todo otra vez. No movía dinero. Si de verdad nadie contesta, el aviso sale al momento, como antes. iOS: no aplica (ya distingue las dos cosas).
- **La lista de una clase ya dice quién llegó, a qué hora y con qué entró (ANDROID y WINDOWS, hz:2d212ea6:D7).** Antes sólo traía nombre y teléfono. Ahora
  cada persona lleva su estado, su hora de llegada y «8 clases», «Wellhub», «Clase pagada», «Sin pago registrado»…, con las palabras del panel. Las
  «Completada» ya salen en la lista y cuentan arriba: una clase terminada decía «0/40». El calendario las cuenta igual (hz:2d212ea6:D4). Sin internet dice de qué hora es la lista, y al volver se pide
  sola. Necesita el SERVIDOR con hz:99e19f75:D14; con uno anterior se ve como antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Mesas: al dividir la cuenta, el porcentaje de propina de cada persona sale de lo que ella paga (ANDROID y WINDOWS, hz:2ff61ccf:D3).** En una
  mesa de $115 en «Partes iguales» entre 2, a la segunda persona el 10 % le salía $11.50, el de toda la mesa; ahora son $5.75, y la hoja dice
  «Porcentajes sobre $57.50». Una sola persona que paga en dos formas sigue viendo el de toda la cuenta. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **«Crear cliente» al hacer una cita ya no se cierra a medio guardar (ANDROID y WINDOWS, hz:94a235df:D13).** La ✕, tocar fuera o «Atrás» cerraban
  la ventana mientras guardaba: el cliente se creaba igual y, si fallaba, el motivo no se veía. Mientras guarda ya no se cierra; al terminar se
  cierra como siempre con el cliente elegido, y si falla el motivo sale junto a «Crear» (en una tableta acostada quedaba fuera de la ventana).
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Crear cliente» en una venta ya cobrada ya no se cierra a medio guardar (ANDROID y WINDOWS, hz:94a235df:D11).** En el detalle, el reembolso y
  el cambio, arrastrar la hoja hacia abajo o tocar fuera la cerraba: el cliente se creaba y no quedaba en la venta. Mientras guarda ya no se cierra;
  al terminar se cierra como siempre, y si falla se ve el motivo. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Mesas: «Regresar el saldo y cancelar» ya funciona en una cuenta recién abierta (ANDROID y WINDOWS, hz:14c40593:D14).** Si la cuenta se abrió
  sin internet y subió con la pantalla abierta, cancelarla con un pago de tarjeta de regalo fallaba hasta salir de la mesa y volver a entrar: se
  pedía con el número provisional del aparato. No se perdía dinero. Ahora usa el de la cuenta ya subida. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Mesas: sin internet, «Pagar» ya dice que esa cuenta tiene un pago por subir (ANDROID y WINDOWS, hz:14c40593:D14).** Si se cobraba en efectivo
  sin conexión y la mesa seguía abierta por otra cuenta, al volver a entrar «Pagar» decía «No se pudo confirmar el saldo de esta cuenta con el
  servidor»: no cobraba dos veces, pero la caja no sabía que ya se había pagado. Ahora dice «Esperando que suba el pago anterior», como con
  internet, y se quita solo al subir; si ese pago quedó por revisar, lo dice. Sólo cambia el texto. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Mesas: un cobro por servicio ya no se pierde si sales de la mesa mientras se aplica (ANDROID y WINDOWS, hz:dcc82294:D4).** Con el servidor sin
  contestar, si tocabas «Aplicar» y luego «Mesas» en la barra de abajo, el cobro se perdía sin aviso y la cuenta podía cobrarse sin el servicio. Ahora
  se guarda en la caja y sube solo, una sola vez. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Calendario: arrastrar dos veces la misma cita ya parte de su hora de ahora (ANDROID y WINDOWS, hz:d4b40380:D11).** Al moverla de 12:00 a 13:00 y
  arrastrarla otra hora, la confirmación decía «12:00 → 13:00» en vez de «13:00 → 14:00», y así quedaba si se confirmaba sin leer. También si
  alguien la había movido en el panel. En Semana pasaba al moverla dentro de la misma hora. iOS: no le pasa.
- **Mesas sin internet: un cobro por servicio puesto a mano ya se suma y la mesa se cobra (ANDROID y WINDOWS, hz:28d26371:D2).** En una mesa abierta
  sin internet, al aplicar «Servicio 10 %» o «Descorche» la cuenta seguía igual y «Pagar» contestaba «Esta mesa tiene cambios sin sincronizar: cóbrala
  cuando se sincronicen.». Ahora entra al total, el porcentaje sube con cada ronda, se cobra en efectivo y el ticket lo trae en su renglón. En la
  ventana sale «Por sincronizar» y se puede *Quitar* mientras no haya salido del aparato. Al volver el internet queda una sola vez. También: «Subtotal (0)»
  ya no enseña lo del servicio, y sin internet la lista de cobros no dice que no hay cuando no se pudo leer. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Mesas: una cortesía ya no se adelanta a un efectivo que falta por subir (ANDROID y WINDOWS, hz:14c40593:D14).** Si la cuenta traía un pago en
  efectivo guardado en el aparato, «Cortesía en la cuenta» de quien tiene el permiso llegaba antes que ese pago y se aceptaba, aunque una cuenta
  con un pago no las admite; sin internet quedaba guardada y se rechazaba al subir. Ahora no sale ni se guarda: dice «No se pudo dar la cortesía» y
  la cuenta explica «Esperando que suba el pago anterior», aviso que se quita solo. Igual con todo lo que una cuenta con un pago no admite: poner o
  quitar un cobro por servicio o un descuento (del catálogo o a mano), canjear puntos, la cortesía o la cancelación de un solo producto, y cambiar los
  comensales (pueden poner o quitar un cobro por servicio). Enviar productos, el nombre, las notas, mover y asignar
  siguen igual. En Más › Cuentas, «Cancelar producto» también espera. Sin un pago por subir nada cambia, tampoco sin internet. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Mesas: si el internet vuelve con el cobro abierto, primero sube la última ronda y luego se cobra (ANDROID y WINDOWS, hz:14c40593:D11).** La
  caja le preguntaba al servidor cuánto falta antes de mandarle la ronda guardada, y cobraba la cuenta sin ella. Ahora espera hasta 5 segundos; si
  no sube, dice «Esta mesa tiene cambios sin sincronizar: cóbrala cuando se sincronicen.» con «Reintentar», y si el servidor no la aceptó, manda con
  el gerente, igual que «Pagar» en la mesa. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Partes iguales» y «Monto personalizado» en Mesas ya no le cobran a la última persona la propina de todos (ANDROID y WINDOWS,
  hz:14c40593:D13).** La propina elegida para toda la cuenta se quita al dividir, la hoja lo dice antes («Al dividir se quita la propina de $7.50 que
  ya estaba elegida.») y cada persona elige la suya. Cerrar la hoja sin dividir la conserva.
  Tampoco la paga quien cubre lo que falta si otra persona ya cobró una parte: se quita y la caja lo dice, con o sin internet. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Mesas: la propina elegida sin internet ya no se pierde cuando vuelve la red (ANDROID y WINDOWS, hz:2ff61ccf:D2).** La caja pedía $330 y, al
  volver el internet, pasaba a $300 sin decirlo. Ahora la propina sigue puesta, y si la cuenta cambió mientras tanto dice «La cuenta cambió: ahora
  faltan $350.00». iOS: no aplica (sus mesas no guardan la propina).
- **Mesas: el efectivo cobrado sin internet ya termina en su pantalla cuando vuelve la red (ANDROID y WINDOWS, hz:14c40593:D11).** El pago subía
  bien, pero la caja se quedaba en «Cobro guardado sin conexión», sin ticket. Ahora enseña el pago con lo recibido y el cambio, imprime el ticket y
  regresa a las mesas. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Al dividir por puesto o juntar cuentas, la propina elegida para el total de antes ya no se queda puesta (ANDROID y WINDOWS, hz:14c40593:D4).**
  Si el MESERO la elegía en «Pagar», salía sin cobrar y después dividía o juntaba, el cobro ya no la volvía a preguntar. Ahora sí, también con
  «Unir» del plano y sin internet. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **La tarjeta de regalo sigue sirviendo si la cuenta cambia de nombre con el cobro abierto (ANDROID y WINDOWS, hz:14c40593:D4).** Si otro aparato
  cobraba la primera cuenta mientras se cobraba «Mesa 4 - 2», ésta pasaba a llamarse «Mesa 4» y la tarjeta contestaba «No se pudo preparar el
  cobro». Ahora el cobro abierto conserva el nombre con que se abrió. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Cortesía, Mover y Asignar desde el plano cambian la cuenta que decía la ventana, o ninguna (ANDROID y WINDOWS, hz:14c40593:D4 y D14).** Con dos
  cuentas en la mesa, si otro aparato cobraba la primera con la ventana abierta, al confirmar se regalaba o se movía la otra. Ahora no se toca
  nada y dice «Esa cuenta cambió de lugar; vuelve a elegirla.». Además, una cuenta con efectivo por subir ya no se regala desde el plano, ni
  completa ni por producto: dice «Esperando que suba el pago anterior». iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Una cuenta ya cobrada en efectivo que todavía no sube ya no acepta que le junten otra (ANDROID y WINDOWS, hz:14c40593:D4).** Al fusionarla o
  unirla desde el plano, «Ya pagada» volvía a «Pagar» y al regresar la red quedaba una operación por revisar. Ahora dice «Esperando que suba el
  pago anterior» y no cambia nada; en la cuenta, «Fusionar cuentas» sale en gris con ese motivo. El dinero siempre estuvo bien. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Al asignar, cancelar, dar cortesía o unir desde el plano, el resultado ya dice bien cuántas cuentas (ANDROID y WINDOWS, hz:14c40593:D4).**
  Decía «1 asignadas a …», «1 cuentas de cortesía» y «1 se aplicarán». Ahora: «1 cuenta asignada a …», «2 cuentas canceladas», «1 se
  aplicará al sincronizar» y «1 falló». iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Deshacer separación» dice «Deshaciendo…» mientras trabaja (ANDROID y WINDOWS, hz:14c40593:D4).** Con la red lenta pasaban unos 8 segundos
  sin nada en pantalla. Ahora el botón cambia de texto y no acepta otro toque hasta que termina. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Sin internet, cobrar lo que queda de una cuenta separada ya termina en «Pago exitoso» (ANDROID y WINDOWS, hz:14c40593:D4).** La original se
  quedaba en «Cobro guardado sin conexión» con un círculo, sin ticket y con su importe en el plano, hasta que volvía la red. Ahora termina
  como la cuenta nueva: dice el cambio, imprime el ticket de lo que quedó y suelta la mesa si nadie más debe. Es un solo pago, como antes.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Desde el plano ya se sabe qué cuenta de la mesa se cancela, se regala, se mueve o se asigna (ANDROID y WINDOWS, hz:14c40593:D4).** Con dos cuentas
  abiertas, esas acciones usan una sola y no lo decían. Ahora dicen «Sólo se cancela la cuenta 1 de 2 ($118.80). Las demás siguen abiertas.», y
  la hoja de la mesa, «Cuenta 1 de 2». Además, al cancelar desde la hoja ya se ve «Cuenta cancelada». iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Una mesa abierta sin internet ya no ofrece una terminal que no la puede cobrar (ANDROID y WINDOWS, hz:14c40593:D4).** Si la red volvía con
  el cobro abierto, «Cobrar con terminal» se prendía y la tarjeta no salía: daba error. Ahora sigue en gris y dice qué hacer: salir del cobro y
  volver a entrar. Mientras no haya internet, dice que la tarjeta lo necesita. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Pagar» → «Dividir cuenta» → «Por producto» ya separa la cuenta de la mesa (ANDROID y WINDOWS, hz:14c40593:D4).** Enseñaba un solo renglón
  con toda la cuenta. Ahora abre «Separar en otra cuenta», igual que desde el menú de la mesa, y si no se puede sale en gris con su razón.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Al separar una cuenta, la propina que se había elegido ya no se queda en la original (ANDROID y WINDOWS, hz:14c40593:D4).** Era de la cuenta
  completa y volvía a salir puesta al cobrar lo que quedó. Ahora cada cobro pregunta la suya, también al deshacer la separación y sin
  internet. Si no se separa, la propina elegida sigue ahí. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Una cuenta separada sin internet que ya tiene un abono dice «Por pagar $64.35» (ANDROID y WINDOWS, hz:14c40593:D4).** Decía sólo «$64.35», como si
  fuera su total. Ahora se lee igual que la original. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Una cuenta separada sin internet sigue bien al volver la red, sin salir de ella (ANDROID y WINDOWS, hz:14c40593:D4).** Su reloj saltaba al de
  la cuenta original, «Cuentas de la mesa» ya no la marcaba «Actual» y el aviso «falta confirmar su importe» se quedaba junto a «Pagar
  $118.80». iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Separar en otra cuenta» ya no promete un cobro que no se puede hacer (ANDROID y WINDOWS, hz:14c40593:D4).** Sin internet y con el
  importe sin confirmar, el botón decía «Separar y cobrar $118.80» y la cuenta nueva no se podía cobrar. Ahora dice «Separar» y avisa que se
  cobra cuando vuelva la conexión. La hoja también avisa «Sin internet» cuando hay WiFi pero nadie contesta. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Sin internet y con un solo efectivo por el total, el cobro de una mesa ya dice qué falta (ANDROID y WINDOWS, hz:14c40593:D4).** Pedía «cobra el
  total con una sola forma de pago» y ya lo era. Ahora dice «toca «Finalizar cobro» y se guarda en este aparato.». No cambia cómo se
  registra el pago. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **En el plano, una mesa chica con varias cuentas ya dice «6 cuentas» completo (ANDROID y WINDOWS, hz:14c40593:D4).** Se leía sólo «6», pegado a
  la orilla. La letra se achica nada más donde no cabe. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **En la lista de mesas, una mesa con varias cuentas dice cuántas tiene (ANDROID y WINDOWS, hz:14c40593:D4).** Decía el importe de una sola,
  como si fuera lo que debe la mesa. Ahora dice «2 cuentas · 0:17», como el plano. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Un cobro en efectivo que empezó sin internet ya no truena si la red vuelve con él abierto (ANDROID y WINDOWS, hz:14c40593:D4).** En una
  mesa abierta sin internet, al tocar el billete salía «Error en el pago · Order not found» y no quedaba cobrado. Ahora termina por donde
  empezó: se guarda y se sube solo. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Tocar «Ver» de un pedido en línea mientras se cobra una mesa ya no te saca del cobro (ANDROID y WINDOWS, hz:d4b40380:D3).** La app se iba a
  «Más» con la mesa todavía «cobrando»; al entrar a «Cobrar», la venta a medias que hubiera ahí se borraba sin aviso y salía «Cuenta Mesa 5», y
  una venta de mostrador podía quedar registrada en la cuenta de esa mesa. Ahora la franja dice «Se abre al terminar el cobro» y los pedidos se
  abren solos al cobrar o cancelar. Mientras tanto, la franja de ventas por revisar abre su lista ahí mismo en vez de irse a «Ventas». iOS:
  ficha en `docs/proyectos/ios-por-hacer.md`.
- **Una clienta registrada sin teléfono ya no sale como «Invitado» en la lista de su clase (ANDROID y WINDOWS, hz:d4b40380:D8).** «Invitado» queda
  sólo para quien no tiene ficha. Sólo cambia el texto. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Con tu propio PIN, la venta empezada ya no se pierde (ANDROID y WINDOWS, hz:d4b40380:D1).** Si te acababan de cambiar los permisos, el plan
  o las reservas, al poner tu PIN en «Cambiar usuario» la pantalla se rehacía y la venta sin cobrar de «Cobrar» se borraba sin aviso. Ahora
  queda en «Carritos guardados» y sale el mismo aviso que cuando entra otra persona; también si los ajustes llegan justo al abrir la app. Sin
  ningún cambio, la venta se queda en pantalla como antes. Y si los permisos o el plan cambian solos a media venta (al volver a la app o la
  red), la pestaña aparece o desaparece y la venta sigue en pantalla, aunque giren la tablet: antes «Cobrar» se vaciaba sin aviso. La cuenta de
  una mesa que se está cobrando, o su saldo tras un abono, ya no se copia a «Carritos guardados». iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Quien no puede entrar a «Cobrar» ya no ve «Inscribir y cobrar» en una clase (ANDROID y WINDOWS, hz:d4b40380:D4).** Recepción inscribía a la
  persona y la app se iba a una pestaña que ese puesto no tiene. Ahora sólo le sale «Solo inscribir», con clientes y con invitados; quien sí puede
  cobrar lo ve igual. Y «Solo inscribir» ya aparta los «Lugares» elegidos: apartaba uno. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **El aviso de que un ticket no salió dura lo que tarda en leerse (ANDROID y WINDOWS, hz:16b4e757:D8).** Al terminar un cobro, los avisos de
  error (impresora, terminal, correo, WhatsApp) se quitaban a los 2.2 s; ahora duran 6 s o hasta tocar fuera. La terminal puede contestar «El
  ticket no salió: la terminal está cobrando con tarjeta. Inténtalo otra vez cuando termine.», que no se alcanzaba a leer.
- **Pantalla de cocina: «Marcar todas listas» dice a cuáles aplica (ANDROID y WINDOWS, hz:f9598584:D11).** Sólo termina las comandas que traen el
  botón «Listo»; las que avanzan por producto se quedan. Preguntaba «¿Marcar todas como listas?» aunque saliera una de cuatro. Ahora, si alguna
  se queda, dice «¿Marcar 1 comanda como lista?», cuál es y que el resto sigue en la pantalla. Si entran todas, la ventana no cambia. Sólo
  cambia el texto. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Pantalla de cocina: «Marcar todas listas» con una sola comanda (ANDROID y WINDOWS, hz:f9598584:D9).** La confirmación decía «Las 1 comandas…» y
  «Marcar 1 listas»; ahora dice «La comanda de Cocina sale de la pantalla» y «Marcar 1 lista». Sólo cambia el texto. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **La calificación del cliente ya se guarda al cobrar en efectivo (ANDROID y WINDOWS, hz:e37ffebf:D4).** Las estrellas de «¿Cómo fue tu
  experiencia?» sólo llegaban al dueño con tarjeta. Ahora también en efectivo, con «Ya pagó de otra forma», con saldo de tarjeta de regalo y con
  la máquina de efectivo; sin internet suben junto con la venta. En una mesa se le preguntan a quien paga cada vez que se toca «Pagar», también
  si la cuenta ya trae un abono: antes, si el mesero salía sin cobrar o dividía la cuenta, se perdían. La propina ya elegida se recuerda, y
  mientras se cobra en partes sin salir se pregunta una sola vez. Necesita el SERVIDOR nuevo; con el viejo cobra igual, sin guardarlas. iOS:
  ficha en `docs/proyectos/ios-por-hacer.md`.
- **Al cobrar una mesa por partes, las teclas no se mueven ni quedan tapadas (ANDROID y WINDOWS, hz:d5513640:D6).** Mientras sale «Entrega el
  cambio» no hay teclas: regresan al tocar «Listo» (antes el aviso tapaba las últimas filas). «Sin terminal conectada» espera a que dejes de
  teclear para entrar. Y en una tableta con la letra grande, el importe se lee en un renglón aunque falte dinero por recibir. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **El teclado ya no tapa el botón de las ventanas (ANDROID, hz:d5513640:D3).** En un teléfono o una terminal, al escribir en una ventana como
  «Importe personalizado», el teclado tapaba «Agregar» y había que cerrarlo para poder tocarlo. Ahora la ventana se acomoda arriba del teclado:
  el botón siempre se ve y, si no cabe todo, lo demás se desliza. WINDOWS se queda como estaba. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **La llegada de una cita se llama igual que en el panel (ANDROID y WINDOWS, hz:c9c10e68:D1).** El botón «Check-in» ahora dice «Marcar llegada»,
  el estado «En curso» dice «Llegó» y el aviso «¡Cliente registrado!» dice «Llegada registrada». El «Kiosco de check-in» de la pantalla del
  cliente se llama «Kiosco de llegadas» (en Ajustes se sigue encontrando con «check-in»). Sólo cambian textos. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Al cobrar una parte de una venta ya no sale un aviso falso de «No salió la comanda» (ANDROID y WINDOWS, hz:fb02e3e1:D7).** Si la cocina
  sólo tiene pantalla y no contesta por el WiFi, la comanda le llega del SERVIDOR desde el primer cobro. En una venta con vales por área se
  sigue avisando hasta que queda pagada. Necesita el SERVIDOR nuevo: esta versión se publica después de él. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Pantalla de cocina sin internet: se quita la barra de abajo que tapaba botones (ANDROID y WINDOWS, hz:f9598584:D4).** La franja de arriba ya dice
  «Sin conexión»; los demás avisos siguen. En la caja el texto queda «Sin conexión: se usa lo último que se guardó en este aparato.». iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Mesas se lee completo en un aparato angosto (ANDROID, hz:9a3fa1e1:D4).** En un teléfono o una terminal (360 dp de ancho), «Mesas» salía
  una letra por renglón, las mesas iban de cuatro en cuatro con el número y el importe partidos, y «Pagar $65.00» ocupaba dos renglones.
  Ahora, ahí, el conteo va debajo del título, van tres por renglón y «Pagar» toma el espacio que sobra; con la letra más grande del teléfono,
  «+ Abrir cuenta» y «Acciones» bajan a otro renglón para que «Mesas» no salga cortado, y «Acciones» ya no dice «Accione». Al cobrar, la mesa
  («Mesa M10 · Cuenta») se lee en un renglón con su flecha: salía en tres, y con la letra grande, una letra por renglón; ahí «Volver a Mesas»
  es sólo la flecha. Al teclear cuánto paga cada quien, las teclas ya no se mueven: con la primera cifra salía «Recibí en efectivo», las
  bajaba, y en un teléfono la segunda cifra caía en otra tecla ($0.58 en vez de $0.50); en la tableta cortaba la última fila. En un
  teléfono el importe ya no se parte junto a «Recibí en efectivo» («$1,240.0» y un «0» abajo), y mientras se ve esa casilla no sale
  «Quedarían $X por pagar» (abajo sigue «Por pagar»). Al seleccionar mesas con la letra grande, «Cancelar» salía en cuatro renglones. Dentro de la
  mesa, «Productos», «Combos y paquetes»
  y la lupa van en un renglón, y el tiempo se elige abajo del menú sin abrir la cuenta, siempre con el elegido a la vista; un toque en un
  hueco de la cuenta ya no llega al menú que está debajo; y en «Acciones» los botones largos («Volver a imprimir comanda») se leen completos,
  en dos renglones y del mismo alto que los demás. Las listas de «Dar de cortesía», «Cortesía en la cuenta» y «Unir cuentas» se deslizan: el
  sexto motivo salía aplastado, sin su texto. En Android 9 y 10 se quita un hueco de 24 dp arriba de toda la app (guardaba lugar para la
  barra del sistema, que ya va escondida), y en un celular la cámara ya no tapa lo de hasta arriba.
  La tableta y WINDOWS se quedan como estaban, menos esto: «Ver cheque», «Seleccionar cheques» y «Un cheque por asiento» dicen «cuenta»;
  «Servicio y entregas» dice cuántos productos hay (un platillo que va a dos estaciones es uno), con un párrafo menos; y «atrás» cierra
  «Agregar cliente» y «Escanear» de una mesa en vez de sacarte de ella, y un toque en un hueco de esas dos ya no llega a lo que está debajo
  (agregaba un producto sin verlo). En una tableta de unos 600 dp de alto las teclas de cobro miden unos 9 dp menos, para que quepan las
  cuatro filas, y cada botón de «Acciones» unos 3 dp más. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Los botones de una cita ya no salen en blanco en un teléfono o una terminal (ANDROID y WINDOWS, tarjeta hz:b7281909:D1).** Abajo de la
  ficha había siete botones apretados en una sola fila: en una pantalla angosta quedaban como círculos sin texto. Ahora cada uno mide lo que
  su texto y, si no caben, bajan de renglón; y salen sólo los que se pueden usar en ese momento (una cita ya confirmada no enseña «Confirmar»
  ni «Completar»). Antes los demás salían apagados. Una cita completada o cancelada ya no trae esa barra.
  iOS: no aplica, allá ya sale así.
- **Dos avisos de la ficha de una cita ya salen en llano (ANDROID y WINDOWS, hz:c9c10e68:D2).** Al marcar «No se presentó» decía «Marcada como
  no-show». Y si otra persona ya había movido la cita, «No se puede cambiar de CONFIRMED a CONFIRMED…»: ahora dice «La reserva ya está en
  «Confirmada». Te la enseñamos actualizada.», como el panel. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **La quinta estrella de la calificación ya se ve en pantallas angostas (ANDROID, hz:e37ffebf:D2).** Tras cobrar, en «¿Cómo fue tu
  experiencia?», la quinta quedaba en un puntito en aparatos de 360 dp de ancho y parecía que el máximo eran 4. Ahora las 5 se encogen
  parejo hasta caber; en tableta, WINDOWS y la pantalla del cliente quedan igual que antes.
- **La barra de abajo marca «Calendario» al volver a una cita (ANDROID y WINDOWS, hz:08b281ad:D3).** Si desde una cita se iba a «Ventas» y se tocaba «Calendario», se veía la cita pero la barra seguía marcando «Ventas».
- **Un cobro que tiene que revisar un gerente ya no detiene el cierre de la caja ni deja fuera al gerente (ANDROID y WINDOWS,
  hz:310453f8:D7).** Si un «Ya pagó de otra forma» se rechazaba o quedaba a medias y se cerraba la caja, la app decía «El cierre de caja
  espera a que suba 1 venta» hasta una hora, y mientras tanto «Cambiar usuario» no dejaba entrar a nadie, tampoco al gerente que tenía que
  resolverlo. Ahora el cierre sólo espera a las ventas que suben solas. Si después se confirma que sí se cobró, esa venta queda registrada
  aparte de ese corte, como ya pasaba. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Dividir una venta «Por producto» ya no manda dos veces lo mismo a la cocina (ANDROID y WINDOWS, hz:fb02e3e1:D6).** La comanda sale completa
  con el primer cobro; el siguiente la repetía con lo que quedaba. Una venta nueva con el mismo producto sí saca la suya. Si a lo que falta le
  cambian la nota («sin nuez»), ese producto vuelve a salir con ella. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Al liberar un tiempo, «Reimprimir» ya no repite la hoja que sí salió (ANDROID y WINDOWS, hz:fb02e3e1:D5).** Si a otra estación le faltó la suya,
  sólo se vuelve a mandar esa, y el aviso dice cuál falta. Si no tenía impresora y se la acaban de poner en el panel, sale ahí. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Lo de una categoría desactivada en el panel ya no se vende (ANDROID y WINDOWS, hz:d5513640:D1).** Al apagar «Desayunos», la caja seguía
  enseñando su botón y sus productos en Cobrar, en las mesas, en el buscador y en los atajos. Ahora no salen, con y sin internet, como en la
  tienda en línea; al escanearlo o buscarlo dice «su categoría está desactivada» y no lo agrega (la ventana se llama «No se pudo agregar», ya no «…el vale»). Lo que ya estaba en una venta o en una cuenta se
  queda y se cobra. En Artículos, «Eliminar» una categoría que todavía tiene productos ya no la apaga en silencio: el SERVIDOR dice por qué
  no se puede, como en el panel, y cuenta también los pausados. Artículos, inventario, combos, reservas, reembolsos y «Cambio» siguen igual. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **El efectivo de una mesa abierta sin internet ya no se queda sin registrar (ANDROID y WINDOWS, hz:2218efb2:D3).** Si la red volvía unos segundos
  con el cobro abierto y se iba otra vez, la caja decía «Se sincronizará cuando haya conexión», pero ese pago no subía nunca: la mesa seguía
  debiendo todo y, al reabrirla, se podía cobrar otra vez sin aviso. Los que quedaron atorados suben solos al actualizar, una sola vez y a nombre
  de quien cobró. Mientras uno no suba, «Pagar» lo dice, también tras salir de la mesa o reabrir la app. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- En «Más › Presupuestos», «Buscar» vuelve a encontrar por importe desde $1,000, con o sin la coma: «1500» o «1,500» (ANDROID y WINDOWS, hz:2218efb2:D5).
- **Enviar el ticket por correo: «correo electrónico» ya lleva acento (ANDROID y WINDOWS, hz:2218efb2:D4).** Sólo cambia el texto. iOS: no aplica
  (la errata es de esta pantalla).
- Los importes que se enseñan en pantalla y en el papel salen siempre con coma de miles y dos decimales («$1,250.00», antes «$1250.00»), también en un aparato configurado en otro idioma: cuenta de la mesa, artículos, presupuestos, clientes, promociones, propina, teclado de Cobrar, pantalla del cliente y vales. El importe no cambia (hz:2218efb2:D5).
- **El Calendario dice por qué está vacío (ANDROID y WINDOWS, hz:d4b40380:D7).** A quien no tiene permiso de ver las reservas (el Cajero de
  fábrica) le salía la semana en blanco, como si no hubiera citas. Ahora lee «No tienes permiso para ver el calendario» y, si el negocio usa el
  PIN de gerente, un botón para pedirlo. Sin conexión o con el servidor fallando también lo dice, con «Reintentar». Si en una recarga fallan sólo
  las clases, las que ya se veían se quedan. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **El Calendario dice desde cuándo no se pone al día (ANDROID y WINDOWS, hz:d4b40380:D10).** El PIN del gerente vale una lectura: después,
  una cita nueva ya no aparecía y nada lo decía. Ahora sale «Sin actualizar desde las 09:02» con «Actualizar», también si falla la recarga;
  sin internet, la hora va en la franja «Sin conexión». iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **El Calendario amanece en el día de hoy (ANDROID y WINDOWS, hz:d4b40380:D12).** Si la app se quedaba abierta de un día para otro, el Calendario
  seguía en la fecha de ayer y enseñaba esas citas como las de hoy, hasta tocar otro día. Ahora pasa solo al día nuevo, también sin internet
  (ahí dice que falta la conexión). Quien estaba viendo otra fecha se queda en ella. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Un retiro por subir, una venta de «Pagar después» o la llave de un vale ya no regresan a como estaban antes si el aparato se apaga de golpe
  (ANDROID y WINDOWS, hz:f04f51bf:D6).** Lo que la caja guarda fuera de su base se escribía en el disco, pero la carpeta no: con un apagón en los
  segundos siguientes volvía la versión anterior. Ahora la caja espera a las dos cosas antes de decir que guardó. Cubre también los cobros mandados a
  la terminal, los carritos guardados, los paquetes por entregar, las cancelaciones de cobro, la comanda que no salió y el folio de una mesa abierta
  sin internet. Cerrar la app o reiniciar normal nunca perdió nada. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Cerrar sesión» y «Cambiar de sucursal» dicen en llano por qué hay que esperar (ANDROID y WINDOWS, hz:47a60776:D10).** Decían «Hay 1 operación
  offline pendiente o en conciliación…»; ahora, igual que «Cambiar usuario»: «Hay 1 operación sin enviar. Espera a que se sincronice antes de cerrar
  sesión.». Frena igual que antes.
- **Quien recomienda a una clienta nueva ya no se queda sin su recomendación (ANDROID y WINDOWS, hz:f0195707:D2).** La caja registraba el código con una
  segunda llamada después de cobrar: sin internet, con la respuesta perdida o si la app se cerraba en ese momento, la clienta tenía su descuento pero
  quien la recomendó no sumaba, y nadie se enteraba. Ahora el código viaja dentro de la venta, también en la que se guarda sin internet y en «Pagar
  después». Un referido nunca frena ni cambia un cobro. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **La tarjeta «¿Te recomendó alguien?» ya no manda por un gerente para algo que no existe (ANDROID y WINDOWS, hz:f0195707:D2).** Con un cliente que ya
  había comprado pedía «un manager para forzar la atribución» y enseñaba un botón apagado. Ahora dice que el código es para la primera compra de un
  cliente y deja «Intentar otro código». Y «Se aplicó 15% de descuento» ya no se come el «de». iOS: ficha en `docs/proyectos/ios-por-hacer.md`.

### Changed
- **En Mesas, cobrar «Por producto» es separar la cuenta, también sin internet (ANDROID y WINDOWS, hz:14c40593:D4).** Se eligen los
  productos de un comensal y «Separar y cobrar $89.10» abre el cobro de su propia cuenta, «Mesa 4 - 2», con su parte del descuento y del
  servicio. Sin internet, las dos cuentas siguen en el aparato con lo que debe cada una y suben en orden al volver. «Deshacer separación»
  regresa los productos mientras ninguna de las dos se haya cobrado ni cambiado; si no se pudo, te quedas en la cuenta que falta por cobrar.
  Lo que no se puede sale en gris y dice por qué. Si otra tablet separó o juntó la cuenta mientras tanto, el cobro lo dice y nunca se
  registra por un importe que ya no es. Necesita el SERVIDOR que manda la parte de cada producto; con uno anterior, lo separado sin internet
  se cobra cuando sube. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Al cobrar una mesa, avisa si falta liberar un tiempo (ANDROID y WINDOWS, hz:fa553db3:D1).** Si algo sigue «En espera de liberar»,
  «Pagar» lo enseña antes de abrir el cobro: «Liberar y cobrar» lo manda a preparar y sigue; «Cobrar sin liberar» cobra y lo deja en espera.
  Antes se cobraba sin decir nada y la cocina no lo preparaba. Sale una vez por cobro, no en cada parte, y también sin internet. Quien no
  puede liberar sólo ve «Cobrar sin liberar». iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«En el local» en lugar de «En tienda» y «Para comer aquí» (ANDROID y WINDOWS, hz:7192648a:D2 y D3).** El carrito, «Cumplimiento», Cuentas,
  el ticket y la comanda dicen lo mismo, y le queda igual a una estética, un consultorio, una tienda o un restaurante. «Pickup» ahora dice
  «Recoger». Las mesas siguen diciendo «Mesa N». Sólo cambia el texto. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Cancelar producto» en la cuenta de una cita (ANDROID y WINDOWS, hz:97e5caff:D4).** Lo que se agregó por error a la cuenta que se abrió al
  llegar una clienta se quita desde Más › Cuentas, con motivo y, si hace falta, el código de un gerente; lo reservado no. Pide internet, no
  se quita dos veces y, si otra caja movió la cuenta, lo dice. Necesita el SERVIDOR que dice qué se puede cancelar. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Al completar una cita, avisa si falta cobrar su cuenta (ANDROID y WINDOWS, hz:97e5caff:D1).** «¡Reserva completada! · Falta cobrar
  $350.00 de su cuenta RES-…», y la ficha lo sigue diciendo mientras deba, con «Cobrar $350.00» ahí mismo. «Completar» no se bloquea ni
  cobra. Si la cuenta está en una mesa, manda a Mesas; sin internet, «Cobrar» se apaga y dice por qué. Necesita el SERVIDOR que dice cuánto
  falta; con uno anterior todo sale como antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Agregar productos» a la cuenta de una cita (ANDROID y WINDOWS, hz:nube0000:na59c6c6).** En Más › Cuentas, la cuenta que se abrió al
  llegar una clienta trae «Agregar productos» junto a «Cobrar»: se buscan o se escanean, con sus opciones, cantidad y nota, y todo se cobra
  junto. Antes había que cobrarlos en otra venta. Sólo con internet; si alguien cambió la cuenta mientras se elegía, no entra y enseña cómo
  quedó. Lo que se vende por peso y los combos se cobran aparte, y lo dice. Esa cuenta también deja cobrar el resto si ya trae un abono.
  Necesita el SERVIDOR que dice a qué cuentas se les puede agregar. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Deshacer llegada» en la ficha de una reserva (ANDROID y WINDOWS, hz:nube0000:na59c6c6).** Una llegada marcada por error se deshace con
  un botón y una pregunta que dice de quién es y a qué hora se marcó; la reserva regresa a como estaba y su cuenta sin cobrar se cancela. Si
  la marcó otra persona, pide el código de un gerente. Si ya se cobró, trae otros productos o se separó, dice por qué no se puede. Sólo con
  internet. Necesita el SERVIDOR que cancela la cuenta. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Los botones de una cuenta por cobrar (ANDROID y WINDOWS, hz:nube0000:na59c6c6).** En Más › Cuentas, «Cobrar» es el único botón fuerte
  y abre de una vez las formas de pago; lo demás va parejo, con contorno. «Cuenta abierta» es una ventana chica y sólo sale si la cuenta
  cambió o no se pudo consultar. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Buscar» de Cobrar abre vacío (ANDROID y WINDOWS, tarjeta hz:310453f8:D1).** Con F3 o tocando la barra, el campo ya no trae lo que
  se buscó antes: se escribe de una vez, sin borrar. En Mesas no cambia. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Vales por área · se quita un solo producto, o se le bajan piezas, sin que se vaya el vale completo (ANDROID y WINDOWS, tarjeta
  hz:310453f8:D2).** En Cobrar, tocar o deslizar un producto de un vale abre su ventana: «Quitar sólo éste», − N + para dejar menos piezas
  («Dejar 8 piezas») o «Quitar el vale completo». Queda «Quitaste Jamón · Deshacer» bajo los productos. «Cancelar productos» quita sólo lo
  marcado. Si el SERVIDOR no contesta, el cobro espera y lo dice; antes, quitar un vale sin conexión no avisaba nada. Si un cambio se quedó
  sin respuesta, al cobrar no se arma la venta con otros importes: la caja se pone al día y pide revisar el total. Un producto por peso
  sólo se quita entero. Con un SERVIDOR anterior sigue como antes (sólo el vale completo). iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Pedidos en línea · «Entregado» apagado mientras falte cobrar (ANDROID y WINDOWS, tarjeta hz:a79a8778:D1).** En un pedido «pagar al
  recoger» que todavía debe, «Entregado» sale en gris y abajo dice «Falta cobrarlo», igual que en el panel. Antes se podía tocar y
  contestaba «Cobra el pedido antes de entregarlo.»; con el PIN de gerente prendido, el gerente ponía su código para nada. Pagado, se
  prende como siempre. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Partes iguales» recuerda cuántas personas faltan (ANDROID y WINDOWS, tarjeta hz:08ce1314:D1).** En Cobrar y en la cuenta de una
  mesa, después de cobrar una parte, «Dividir» abre en «Partes iguales» con «Faltan por pagar» y el número que queda: $400 entre 4
  cobra $100 a cada quien (antes volvía a 2 y pedía $150). Si falta una persona, el botón dice «Cobrar lo que falta». El número se puede
  cambiar, y «Atrás» deja elegir otra forma. Cancelar o rechazar un cobro no lo baja; si lo que se debe cambió, o se sale al plano, se
  vuelve a preguntar. De paso: con pagos preparados y sin registrar en la mesa, «En partes iguales» pide registrarlos o quitarlos primero,
  igual que «Pagar» (antes abría el cobro por la cuenta entera). iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Un paquete sale como paquete en la pre-cuenta y en el ticket reimpreso (ANDROID y WINDOWS, hz:eee2741e:D2).** Antes cada
  pieza salía suelta («1 × Café $50.00» junto a $30.00) y no se entendía por qué costaba menos. Ahora sale el nombre del paquete con
  su precio y debajo sus piezas sin importe, como ya salía al cobrar. Aplica a la pre-cuenta, al ticket de una mesa y a
  «Reimprimir». Si el SERVIDOR no manda el nombre del paquete, sale como antes. Lo pesado dice sus kilos también al reimprimir.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **«Crear producto» sin internet lo dice en español (ANDROID y WINDOWS, hz:310453f8:D10).** El aviso «No se pudo crear» enseñaba el
  texto del sistema en inglés («Failed to connect to…»). Ahora dice «Sin conexión. Revisa la red e inténtalo de nuevo.», o que el
  servidor tardó demasiado. Lo que contesta el SERVIDOR en español sale igual. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **El recibo que se manda a la terminal lleva el nombre de cada descuento (hz:eee2741e:D3).** La terminal imprime «Martes 2x1» en
  vez de «Descuento» si ya trae la versión que lo entiende; una vieja lo ignora. Las piezas de un paquete van en la nota de su
  renglón, no como renglones de «$0.00». El papel nunca dice la razón interna de un descuento viejo. iOS: en la misma ficha.
- **«Atrás» dentro de un atajo de Cobrar regresa a los atajos (ANDROID, hz:94a235df:D9).** En Descuentos, Cupones, Cancelar productos, Cortesía,
  Carritos guardados y Crear producto, el botón o gesto «Atrás» hace lo mismo que su flecha. Antes minimizaba el POS. iOS y WINDOWS: no aplica.
- **«Atrás» cierra «Buscar» y «Crear producto» (ANDROID, tarjeta hz:310453f8:D5).** Con «Buscar» abierto en Cobrar o en una mesa, el botón
  o gesto «Atrás» lo cierra y lo deja vacío, igual que su «←». Antes minimizaba el POS y, en una mesa, pedía salir de ella. En «Crear
  producto» cierra la pantalla, igual que su ✕; mientras guarda no hace nada. Sin nada abierto, «Atrás» no cambia. iOS y WINDOWS: no aplica.
- **Estrellas de la calificación redondas y con su palabra (ANDROID y WINDOWS).** En «¿Cómo fue tu experiencia?» las 5 estrellas
  salen rellenas en gris suave y con las puntas redondeadas (antes: contorno delgado y picudas). Al tocar una se pintan en ámbar
  hasta esa, con un brinquito, y abajo dice qué significa: «Mala», «Regular», «Buena», «Muy buena» o «¡Excelente!» («Toca una
  estrella» mientras no hay). En la pantalla del cliente ya no salen las 5 pintadas (parecía un 5 de 5): salen en gris y se pintan
  hasta la que el cliente aprieta, con el color del negocio si tiene. «Continuar», «Omitir» y lo que se manda no cambian.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **La palabra de la calificación ya no parece un botón (ANDROID y WINDOWS).** En «¿Cómo fue tu experiencia?», «Muy buena» (o la
  que toque) sale pegada a las estrellas, como etiqueta ámbar con una estrellita; «Continuar» es más ancho y queda más abajo, y
  «Omitir» sale en gris. Antes eran tres renglones negros iguales y se confundían. Textos, teclas (F12, Esc) y lo que se manda no
  cambian. iOS: va en la misma ficha de las estrellas.
- **En un aparato nuevo, quien tiene varias sucursales elige a cuál entrar (ANDROID y WINDOWS, tarjetas hz:23ae0a89:D1 y D3).** Tras iniciar
  sesión sale «¿A qué sucursal vas a entrar?»; desde ahí, ese aparato entra directo a la última que usó. Con una sola sucursal nada cambia. Con
  10 o más hay buscador. Si se va el internet al tocar, lo dice y se vuelve a tocar; «Atrás» descarta la entrada. En Cobrar, quien tiene varias
  ve «Sucursal: …» bajo «Vendiendo». Con un SERVIDOR anterior entra como hoy. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.

### Added
- **Un descuento se puede poner solo en la caja (ANDROID y WINDOWS, hz:3d4be3d8:D3).** El dueño marca en el panel un descuento de porcentaje con «Se pone
  solo en la caja» y, al agregar un producto que participa, en su día y su hora, entra ya rebajado y con su nombre: en Cobrar, en Mesas y al agregar
  productos a la cuenta de una cita, con y sin internet. La ficha y la ventana de peso dicen antes de agregar con cuánto entra. Lo agregado
  en la hora conserva su descuento aunque se cobre después, también si se cambia la cantidad de ese renglón; al tocar el producto otra vez, cuenta la
  hora de ese momento. Se quita con «Quitar», y no regresa solo. Nada cambia hasta que el dueño marque uno. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Cambiar de persona sin internet, con el mismo PIN (ANDROID y WINDOWS, hz:45c542ef:D4).** «Cambiar usuario» y la pantalla bloqueada pedían
  internet: si se caía, todo quedaba a nombre de quien ya estaba adentro. Ahora entra quien ya había entrado antes en ese aparato, con sus permisos, y
  cada venta, ronda, merma y movimiento de caja se sube después a nombre de quien lo hizo. Quien nunca ha entrado ahí necesita internet la primera
  vez, y tres PIN que el aparato no conoce piden esperar 30 segundos. Al volver el internet no hay que poner el PIN otra vez, salvo que se lo hayan
  cambiado o ya no trabaje ahí. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **El reloj checador funciona sin internet (ANDROID y WINDOWS, hz:45c542ef:D4).** Entrada, salida y regreso del descanso se guardan en la caja con la
  hora del toque y suben solos. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Pedir el anticipo de una cita desde la caja (ANDROID y WINDOWS, hz:0e9fdf20:D23).** En la ficha, «Pedir anticipo» manda la liga por WhatsApp o
  la deja lista para copiar; mientras no lo paguen se puede volver a mandar o quitar. Al crear la cita, un interruptor abre su ficha con esa ventana
  lista. Con la respuesta perdida, repetirlo no pide dos ni manda dos mensajes. No se ve hasta que Avoqado lo encienda en el SERVIDOR. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Cancelar una cita o marcar que no vino pregunta qué se hace con lo que ya pagó en línea (ANDROID y WINDOWS, hz:0e9fdf20:D4).** «¿Qué hacemos con sus
  $300.00?»: «Se le devuelven» o «El negocio se los queda», sin nada marcado de antes. Si toca devolverle, no pregunta: dice «Se le devuelven $300.00 a
  su tarjeta.». Antes se cancelaba sin decir nada de ese dinero. Quien no puede cancelar marca «No se presentó» igual, y el dinero queda para que un
  gerente conteste en la ficha: una cita cancelada o «No se presentó» sigue preguntando ahí hasta que alguien lo decida, también «Sí vino: ya se los
  descontamos». Si otra persona ya había contestado otra cosa, o el banco rechazó la devolución, lo dice en vez de «listo». La ventana dice la fecha y
  la hora de la cita: si se las cambian mientras se decide, se vuelve a elegir, y con la hora de antes no se guarda nada. Vale para el depósito que se
  paga al reservar en línea, no sólo para el anticipo que pide el personal. Sólo con internet. Necesita el SERVIDOR nuevo; con uno viejo se ve como antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Quitar a alguien de una clase o cancelarla dice qué pasa con lo que pagó en línea (ANDROID y WINDOWS, hz:0e9fdf20:D4).** Al quitar a alguien sale la
  misma pregunta. «Cancelar sesión» avisa «Se devuelven $900.00 en total de 3 reservas pagadas en línea.» y, al terminar, «Se pidió devolver …» con
  lo que de verdad se mandó devolver, o que esa cancelación no pidió ninguna devolución; mientras tanto, el botón dice «Cancelando…». Si el SERVIDOR no
  contesta o falla, dice que no sabemos si se guardó y vuelve a leer la clase. Necesita el SERVIDOR nuevo; con uno viejo se ve como antes. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **«Cobrar» le dice depósito a lo que se pagó al reservar en línea (ANDROID y WINDOWS, hz:0e9fdf20:D4).** «Anticipo» queda para lo que pidió el
  personal. Con un SERVIDOR viejo sigue diciendo «anticipo». iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Cobrar avisa si el cliente ya dejó un anticipo de su cita de hoy (ANDROID y WINDOWS, hz:0e9fdf20:D1).** Al elegirlo sale «Ana trae $300.00 de
  anticipo de su cita de hoy a las 4:00 p. m. Cóbrale desde su cita y quita su servicio de esta venta.», con «Abrir su cita». Quien no puede ver
  reservaciones lee «No le cobres aquí ese servicio: quítalo de esta venta, pide que marquen su llegada y cóbrale en Más › Cuentas, ya con el anticipo
  descontado.», o «en Mesas» si la cita tiene mesa. Si la cuenta de su cita ya está abierta dice la hora de la cita, cuánto falta y dónde se cobra: Más ›
  Cuentas, con su folio, o Mesas. En un aparato que no está en modo Mesas dice «en Mesas, en un aparato que esté en ese modo», y la ficha de la cita
  también. Si ya se cobró, sólo avisa cuando la venta trae uno de sus servicios o un importe tecleado, y agrega «Si se la reembolsaron, cobra sólo lo que le
  devolvieron.». Al inscribir a una clase, la venta que es nada más esa clase no avisa; con
  otro producto, un importe libre o más lugares que los inscritos, sí. Elegir otra vez al mismo cliente vuelve a preguntar. El aviso queda fijo sobre
  «Guardar carrito» y «Cobrar», también con el carrito vacío. Sólo avisa: nunca frena la venta, y sin internet no aparece. Necesita el SERVIDOR nuevo; con uno viejo se ve como antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Al cobrar en Mesas la cuenta de una cita se ve lo que ya pagó en línea (ANDROID y WINDOWS, hz:0e9fdf20:D1).** «Pagos», la pantalla final y el ticket
  dicen «Pagado en línea $300.00»; antes decían «Aún no hay pagos.» y «Ajustes $300.00». Lo que se cobra no cambia. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **La ficha de una cita pregunta «¿Qué pasó en la caja?» si quedó un anticipo sin usar (ANDROID y WINDOWS, hz:0e9fdf20:D1).** Se contesta con un
  toque: «Todavía no le cobramos» marca su llegada y abre su cuenta con el anticipo descontado; «Le cobramos sólo lo que faltaba» marca su llegada y
  no mueve dinero; «Le cobramos todo» le regresa el anticipo a su tarjeta, y «No vino» marca «No se presentó». Las dos últimas preguntan antes, y
  también lo que ya no tiene regreso y marcar la llegada a más de una hora de su cita («Su cita es a las 16:00»). Quien no puede devolver lee «Si ya
  le cobraron todo, pide a un gerente que conteste.». Si su cuenta se abrió sin descontar el anticipo, la ficha no ofrece «Cobrar» esa cuenta completa
  mientras todavía se pueda «Deshacer llegada» (hz:0e9fdf20:D4).
  Mientras una va en camino se apagan las demás y los botones de la cita; si el SERVIDOR no contesta, dice que no sabemos si se guardó y no la manda
  otra vez. Sólo con internet. Devolver pide el permiso de cancelar reservaciones, y quien no puede editarlas lee «Pide a un gerente que conteste».
  Necesita el SERVIDOR nuevo; con uno viejo se ve como antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **La ficha de una cita se pone al día sola mientras falta algo de su anticipo (ANDROID y WINDOWS, hz:0e9fdf20:D1).** Cada 30 segundos, y en cuanto
  vuelve el internet: el pago del cliente, lo que contestó otra caja y la devolución aparecen sin salir y volver a entrar. No pisa una respuesta en
  camino, y un repaso que falla no dice nada.
- **«Sí llegó» dice si no se pudo abrir la cuenta de quien dejó anticipo (ANDROID y WINDOWS, hz:0e9fdf20:D1).** Antes decía «Llegada corregida». Y
  «Deshacer llegada» ya no promete que el anticipo se conserva cuando su devolución ya salió.
- **La ficha distingue el anticipo que pidió el personal del depósito de la reserva en línea (ANDROID y WINDOWS, hz:0e9fdf20:D1).** Dice «Anticipo» y
  en qué va: sin pagar, pagado, descontado en la caja, devolución en proceso o devuelto. Si el banco rechaza la devolución lo dice, con «Avoqado ya lo
  está revisando: no le digas que ya la tiene». Necesita el SERVIDOR nuevo; con uno viejo se ve como antes. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Los pedidos en línea ya pagados con tarjeta que se preparan al llegar se ven y se entregan sin cobrarlos otra vez (ANDROID y WINDOWS,
  hz:be9ff982:D1).** En «Se prepara al llegar» salen con su monto y «Pagado» (o «Confirmando el pago» mientras el banco contesta). Al tocar «Ya
  llegó» dice «Folio W4K7 · Ya está pagado: entrégalo», el pedido pasa a «Por entregar» y su comanda sale; si no sale, esa caja lo avisa,
  también si se corta el internet justo después del toque. Nunca abre el cobro ni ofrece «Cancelar pedido». Lo puede tocar quien actualiza pedidos aunque no cobre. Uno que venció dice que lo resuelve el dueño desde
  el panel. En «Cuentas», la de uno que todavía no llega no ofrece «Reimprimir comanda», tampoco sin red; el ticket de la venta sí. Necesita el
  SERVIDOR nuevo; con el viejo todo queda igual. Y un pedido que no se pidió hoy dice su día junto a la hora («21 dic, 22:40»), igual que «Vale hasta
  el 21 dic a las 14:00». «Ya llegó» y, en «Por entregar», «Listo» y «Entregado» contestan tras medio segundo sin toques desde que aparecen o
  se mueven: repetir el toque de «Ya llegó» ya no marca un pedido como listo ni manda a cocina el de otra persona. Y
  si no se pudo confirmar, el botón vuelve en cuanto sale el aviso que pide tocarlo otra vez. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Repetir el toque en un pedido en línea ya no marca el de otro cliente (ANDROID y WINDOWS, hz:24d26862:D4).** Dos toques seguidos en «Listo» o
  «Entregado» marcaban también el pedido que subía a ese lugar, y «Entregado» no se deshace; el segundo toque de «Ya llegó» también podía caer en uno
  de ellos. Ahora «Listo», «Cobrar», «Reimprimir» y «Entregado» contestan tras medio segundo sin toques desde que aparecen o se mueven. Los botones se
  ven igual. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **El gerente ve en el panel que una impresora de cocina no imprime (ANDROID y WINDOWS, tarjeta hz:ffa5d034:D3).** Cuando una comanda no
  sale, la caja le manda al SERVIDOR la lista de lo que falta y el panel dice «Cocina · no imprime desde las 2:32 p.m.: faltan 2
  comandas», aunque la segunda sea de la misma cuenta. Se quita solo cuando salen o alguien toca «Ya la canté». En la caja no cambia nada.
  Va en segundo plano y nunca detiene una venta; sin internet, o si cierran la app, llega al volver la red con la hora en que falló.
  Necesita el SERVIDOR que recibe la lista; con uno anterior no pasa nada. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **La pantalla de cocina que se prende tarde se pone al día sola, sin internet (ANDROID y WINDOWS, tarjeta hz:74e85c6b:D2).** Si la
  pantalla de una estación estaba apagada mientras se vendía sin internet, al abrirla la caja le manda por el WiFi del local lo que no
  recibió en las últimas 8 horas. Cada comanda sale en su lugar por la hora en que se pidió, con «Llegó tarde · revisa si ya se preparó»,
  y se puede terminar ahí mismo sin internet. La hoja de respaldo sale igual, y la que ya sobra no. Si la estación no tiene impresora, la
  caja dice «Su pantalla no contesta. En cuanto la prendan, la comanda le llega sola.». 🔴 Se publica DESPUÉS del SERVIDOR que trae el PR
  #1383 de avoqado-server: con uno anterior, al volver internet la cocina ve dos veces la venta de Mostrador que salió en papel y pierde
  lo que marcó. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Ventas por categoría en el corte de caja, en pantalla y en papel (ANDROID y WINDOWS, tarjeta hz:310453f8:D3).** El corte dice cuánto
  se cobró de cada categoría y cuántas unidades, ya con descuentos y sin propina, y su total es el de «Ventas netas». Lo ve quien hace
  el corte, sin «Ver reportes»; con conteo a ciegas, hasta cerrar la caja. Sin internet el corte se cierra e imprime igual y dice que
  esa parte aparece al volver a imprimirlo. Necesita el SERVIDOR con `cash-drawer/category-breakdown`; con uno viejo la
  sección no sale. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Mesas · la pistola de códigos agrega en la cuenta (ANDROID y WINDOWS, tarjeta hz:01dc5c72:D1).** Con la cuenta de una mesa abierta,
  disparar la pistola (o el lector de la Sunmi) agrega el producto a lo que falta por mandar, igual que tocarlo: con opciones, abre su
  ficha; con un código que no existe, dice «Producto no encontrado». Antes no pasaba nada, salvo en Acciones › Escanear. Con el cobro o
  una ventana encima no agrega; con la ficha de opciones abierta sí, como en Cobrar. Funciona sin internet. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Mesas · el plano avisa «No salió la comanda» (ANDROID y WINDOWS, tarjeta hz:ffa5d034:D1).** Si el mesero manda la ronda (o marcha un
  tiempo), regresa al plano y la impresora de cocina no contesta, el aviso le sale ahí mismo, con «Volver a imprimir» y «Ya la canté».
  Antes sólo se veía en Cobrar. En los dos lados dice también qué trae la comanda («2× Taco, 1× Agua») y si falta lo de otra estación.
  Con varias, la que se lee no cambia sola: si deja de estar pendiente, dice «Ya no está pendiente la comanda de: Mesa 5 · folio …» y la siguiente
  se ve al tocar «Ver la que falta». Tocar afuera sólo lo esconde: la caja sigue intentando. Con la pantalla bloqueada, espera a que
  alguien entre. Funciona sin internet. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Corte que cuadra con el banco (ANDROID y WINDOWS, tarjeta hz:80ad6cb1:D1).** Si la sucursal lo prende en el panel (viene apagado), el
  corte de caja y el «Corte parcial», en pantalla, papel y reimpresión, salen en tres partes: «Efectivo», «Lo deposita Avoqado» (lo que
  cobraron las terminales de Avoqado y lo cobrado en línea, antes de comisiones) y «Otras formas de pago», cada una con su nombre. Así la
  tarjeta registrada a mano ya no se suma a la de la terminal. Las propinas salen igual de separadas y el conteo ciego sigue ocultando lo
  mismo. Un corte ya firmado se reimprime como se firmó. Apagado, o con un SERVIDOR viejo, el corte sale como siempre. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Entrar con Google en el POS (ANDROID y WINDOWS, tarjeta hz:6bfcd3a1:D1).** En la pantalla «Iniciar sesión», debajo de «Siguiente», hay una «o»
  y el botón «Continuar con Google». En ANDROID se abre Google en una pestaña de incógnito de Chrome
  (necesita Chrome actualizado); en WINDOWS, en una ventana aparte de Microsoft Edge que se cierra y se borra sola. La persona escribe su correo
  y contraseña de Google y el POS entra solo; no queda nada en el aparato (ni la cuenta en Ajustes ni la sesión del navegador). Mientras espera en
  WINDOWS dice «Termina en tu navegador…» y trae «Cancelar»; a los 3 minutos sin respuesta avisa. Sólo entran cuentas que ya existen: el POS nunca crea cuentas ni negocios, y los avisos dicen qué hacer
  (sin cuenta, cuenta ligada a otra cuenta de Google, cuenta con contraseña sin Gmail, sin internet, aparato sin Chrome actualizado o sin Edge, o caja bloqueada). Necesita el SERVIDOR con la ruta nueva de Google del POS; con uno viejo avisa que no está disponible y se entra con correo y
  contraseña. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
  En WINDOWS, Edge se abre de invitado y sin sincronizar (no baja contraseñas ni pestañas de la PC); si las reglas de Edge de la PC lo impiden, avisa y se entra con correo y contraseña. En ANDROID sólo se usa Chrome.
- **Mesas · el «Quitar» de una rebaja fija del cobro de vales sale en gris con su razón (D15, tarjeta hz:e82938e1:D15).** En el
  diálogo «Descuentos» de una mesa, la rebaja del vale y la del producto suelto de esa venta se siguen viendo con su monto, pero
  «Quitar» sale apagado con «Fija: viene del cobro de vales», y tocar la fila dice por qué («Esta rebaja quedó fija al cobrar los
  vales y no se quita desde la caja. Si hay que cambiarla, avisa a un encargado»). Antes se veía activo y el SERVIDOR contestaba un
  aviso al tocarlo. Las demás rebajas no cambian. Necesita el SERVIDOR con D15 (`congeladoPorVales`); con uno viejo queda como
  antes. La copia sin red guarda la marca. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Descuento que «requiere aprobación» (D4, founder «B», 12-nov).** Un % o fijo del catálogo con «Requiere aprobación» lo
  aplica directo quien tiene «Aplicar descuentos en TPV» (de fábrica gerente, admin y dueño). A quien no, le sale el teclado del
  PIN de un gerente sin cambiar de sesión: en Mesas al aplicarlo, en Mostrador al cobrar (antes de crear la venta y de apartar el
  efectivo). Sin red no entra para nadie y lo dice; nunca se encola ni dice «Descuento aplicado» sin el servidor. Con el PIN de
  gerente apagado, dice que lo aplica alguien con el permiso. «Pagar después» con ese descuento sólo con el permiso y nunca sin
  red. Una venta con cortesía y este descuento pide los dos PIN. Necesita el SERVIDOR con D4. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **El descuento del cliente se pone solo en el carrito (D2, Flautas Coyoacán; founder 11-nov).** Al elegir un cliente con
  descuento asignado, el carrito de Mostrador lo pone solo en su línea con «Quitar» y el total ya sale rebajado (también en
  WINDOWS). Sin el permiso «Aplicar descuentos», aviso y «Pedir autorización»: el gerente ve «Descuento de <Nombre> −$X» y su
  PIN vale hasta ese monto (si la cuenta crece, se pide otra vez). Nunca se suma a otro descuento de cuenta, cupón, referido,
  premio de sellos ni combo; no se pone al cobrar una mesa. Una venta con este descuento siempre crea orden (nunca el cobro
  rápido) y sin red sube con el monto que se cobró. El descuento de cuenta se calcula al centavo exacto (375 ¢ al 9.2 % = 35 ¢).
  Necesita el SERVIDOR con D2. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **POS de Windows: F12 = «Agregar» en la hoja de venta por peso (founder, 4-nov, cremería).** Con la hoja abierta, F12 hace lo mismo que el botón «Agregar • $X» y la tecla se ve en chiquito junto a él; sin un peso válido no hace nada. Mientras la hoja está abierta F12 nunca cobra el carrito; cerrada, F12 sigue siendo Cobrar. Dos F12 seguidos agregan una sola línea (también dos clics). Con un aviso encima de la hoja, F12 espera. Sólo Windows; Android sin cambios. iOS: no aplica (atajo de teclado de Windows).
- **Nota por artículo en Mesas («sin aceite»).** En la ronda que todavía no se manda, tocar el nombre de un artículo abre «Nota del artículo»; la nota se ve en naranja bajo el artículo, viaja a cocina con la ronda (`ADD_ITEMS.items[].notes`) y se guarda en el aparato antes de tocar la red, así que sobrevive a cerrar la app y a no tener internet. Un mismo producto con nota y sin nota quedan en líneas separadas. No aplica a líneas de combo/promoción ni mientras la ronda se está enviando. iOS: pendiente (fase iOS de Mesas).

### Fixed
- **Caja · «Abrir caja» avisa lo que ya se cobró en efectivo antes de abrir (ANDROID y WINDOWS, tarjeta hz:nube0000:nadb8e1e).** Si hoy ya se
  cobró con la caja cerrada, la hoja dice cuánto y pide el fondo sin ese dinero, porque al abrir se suma solo: «Fondo (sin los $461.00)» y
  «Con esos $461.00, la caja empieza con $1,461.00.». Antes, quien contaba todo el cajón lo tecleaba otra vez y el corte firmaba un
  «Faltante» que no existía. Mientras se cuenta el cajón, el importe se pone al día solo si otro aparato cobra o devuelve, y el aviso dice
  hasta qué hora cuenta («de 9:11 a 16:40»). La primera vez que pregunta, el botón dice «Revisando…» (4 s como mucho). Sin red desde el
  principio se abre como siempre, sin el aviso. Un punto solo ya no abre con fondo de cero, y el campo no acepta un importe que no quepa.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **WINDOWS · la Tienda sale con el número de versión de Android.** Si la publicación de Android tardaba más de 30 minutos, el paquete decía
  «73»; ahora la espera hasta 90.
- **Mesas · unir dos cuentas ya no deja avisos falsos ni cobra de menos (ANDROID y WINDOWS, tarjetas hz:b7db38c8:D1 y D2).** Si la unión
  entró y se perdió la respuesta, el reenvío se confirma solo; antes salía «1 operación necesita revisión» aunque las cuentas sí se
  juntaron. Y si el servidor rechazó una ronda de una de las cuentas unidas, «Pagar» y la pre-cuenta de la cuenta donde quedó todo lo
  dicen y esperan al gerente, aunque la haya unido otra caja; antes se cobraba sin esos productos. Necesita el SERVIDOR nuevo; con uno
  viejo sigue como antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Cuentas · «Abiertas» tocada mientras la lista carga ya enseña sólo las abiertas (ANDROID y WINDOWS, tarjeta hz:6745134d:D3).** Si se
  elegía un filtro o se buscaba con la lista todavía en camino, se quedaban a la vista todas las cuentas hasta jalarla. Ahora, al terminar
  la que venía en camino, se pide sola la que se eligió. Vale igual para Ventas (al terminar una devolución con la lista en
  camino) e Informes. Además, si otra caja vende mientras se baja en la lista, la app ya no se cierra, ni mezcla dos listas, ni
  se salta cuentas; al elegir otro filtro no se quedan a la vista las cuentas del anterior; y si el servidor falla al bajar, lo dice con
  «Reintentar» (hz:e255fb63:D12). iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Ventas ya no se cierra al bajar la lista mientras otra caja cobra (ANDROID y WINDOWS, tarjeta hz:85cc037f:D3).** Si entraba una venta
  de otra caja mientras se bajaba la lista, un cobro llegaba repetido y el POS se cerraba. Ahora lo que sigue se pide desde el último
  cobro a la vista: no se repite ni se salta ninguno. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Pedidos en línea · el paquete de clases ya no sale en la comanda (ANDROID y WINDOWS, tarjeta hz:3a184f5b:D7).** Un pedido con un
  paquete y algo que preparar imprime sólo lo que se prepara; si trae puros paquetes no sale papel.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Al entrar otra persona, la venta de la anterior ya no se queda en pantalla (ANDROID y WINDOWS, tarjeta hz:83064746:D3).** Si la hoja de
  «Cambiar usuario» se cerraba justo cuando el PIN ya había pasado, entraba la otra persona pero seguían la pantalla y la venta abierta de la
  anterior. Ahora la pantalla se rehace en cuanto queda instalada la sesión nueva, pase lo que pase con esa hoja o con la pantalla bloqueada.
- **Un paquete vendido queda a nombre de quien lo vendió (ANDROID y WINDOWS, tarjeta hz:1f4cd856:D1).** Si la cajera vende un paquete sin
  internet y antes de que suba entra otra persona con su PIN (o se vence la sesión, o se cierra la app), la venta sube a nombre de la cajera;
  antes salía a nombre de quien estuviera dentro. Nadie espera para entrar y en la caja no cambia nada. Con un SERVIDOR viejo sigue como
  antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Cuentas · lo vendido sin internet sale solo al volver el WiFi (ANDROID y WINDOWS, tarjeta hz:6745134d:D2).** Con Más › Cuentas abierta,
  la lista se leía antes de que subieran las ventas guardadas en el aparato y no las enseñaba hasta jalarla. Ahora se vuelve a leer en cuanto
  el servidor confirma («Pagar después», efectivo y Mesas), con el mismo mecanismo de Ventas.
- **Cuentas · la primera cuenta del día se ve sin jalar la lista (ANDROID y WINDOWS, tarjeta hz:6745134d:D1).** Con Más › Cuentas cargada
  sólo con días anteriores, la primera cuenta de hoy entraba arriba de lo que se veía: la lista seguía en «AYER» y parecía que no se había
  guardado. Ahora, si la lista estaba hasta arriba, sube sola para enseñarla (como ya hace Ventas); si la persona ya había bajado, no se mueve.
- **La ficha del cliente ya no dice «Sin paquetes activos» cuando no pudo leerlos (ANDROID y WINDOWS, tarjeta hz:1f4cd856:D2).** Sin
  internet, o si el servidor falla, dice «No se pudieron cargar sus paquetes. Puede que sí tenga…» con «Reintentar»; y «Vender paquete» ya no dice «No hay
  paquetes disponibles» cuando no pudo leer la lista. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **La comanda que no salió ya no se pierde (ANDROID y WINDOWS, tarjeta hz:ffa5d034:D2).** En Cobrar y en Mesas, la comanda queda guardada en
  el aparato antes del recibo y del primer intento. Si la app se cierra o alguien sale de la pantalla mientras insiste, sale al volver la
  impresora, con «ATRASADA · se pidió a las 14:07» y sólo en las estaciones que faltaban. Si quitan la impresora para cambiarla, la hoja espera a
  la nueva; y si esa estación también tiene pantalla y tampoco contesta, sale de respaldo en otra impresora. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **Una comanda atrasada sale sin lo que ya se canceló (ANDROID y WINDOWS, tarjeta hz:ffa5d034:D6).** Antes de mandarla, la caja le pregunta al
  SERVIDOR qué productos se cancelaron mientras tanto, en esa caja o en otra, y los quita del papel; si ya no queda nada, no sale y el aviso se
  quita. Sin internet, o con un SERVIDOR viejo, sale completa como antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Cobrar · el aviso «No salió la comanda» ya no cambia solo (ANDROID y WINDOWS, tarjeta hz:4268d38a:D2).** Si otra comanda fallaba mientras
  la cajera leía una, el aviso cambiaba a la nueva y «Ya la canté» quitaba la que nadie había cantado. Ahora se queda la que está leyendo y
  dice «Hay otra comanda sin salir.»; si esa sale sola, dice «Ya no está pendiente la comanda de: En tienda · folio …» y la otra se ve al
  tocar «Ver la que falta», como en el plano de mesas. El aviso de una estación sin impresora espera su turno y ya no se pierde al empezar
  otra venta. Funciona sin internet. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **El ticket de una cuenta cobrada de un solo pago trae sus productos y su folio (ANDROID y WINDOWS, tarjeta hz:ea7cb746:D2).** Al cobrar
  desde Más › Cuentas (o un pedido en línea en caja) el papel decía «1 Saldo pendiente» y los últimos 4 del id. Ahora trae productos,
  descuento, propina, folio, «Recibido» y «Cambio»; también si un premio o una cortesía la dejó en $0. Lo vendido por peso dice sus kilos,
  también en la precuenta y en el ticket que imprime la terminal. «Imprimir ticket» espera hasta 5 s si el internet está lento. Sin red o
  sin respuesta del SERVIDOR sale el ticket de ese cobro, como antes. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Una comanda con nombre largo ya sale en rollos de 58 y 80 mm (ANDROID y WINDOWS, tarjeta hz:d97109a2:D4).** Si «Mesa 10 · ¡MARCHAR
  Plato fuerte!» (o el nombre de una cuenta) no cabía en un renglón, la hoja completa fallaba en cada intento. Ahora baja al siguiente.
- **«¡Marchando…!» ya no sale si la cocina no imprimió (ANDROID y WINDOWS, tarjeta hz:d97109a2:D4).** Al tocar «¡MARCHAR!» en un
  tiempo de la mesa, la app imprimía una vez, no miraba si la hoja había salido y siempre decía «¡Marchando…!». Ahora lo dice sólo
  cuando salió. Si la impresora no contesta, avisa «Todavía no sale la comanda de: Cocina» y sigue insistiendo un par de minutos; si no salió,
  dice «No salió la comanda de: Cocina» y la guarda para imprimirla cuando la impresora vuelva, igual que una ronda. Regresar al plano
  no la cancela, y tocar otra vez mientras va en camino no saca otra hoja. La hoja queda guardada antes de imprimir: si la app se cierra,
  sale al volver a abrirla. Cada toque manda el tiempo completo, como siempre, y ahora la hoja lo dice: «TIEMPO COMPLETO · 14:07». La que sale
  tarde dice «ATRASADA · se pidió a las 14:07», y un toque nuevo ocupa el lugar de la pendiente: la caja no repite las dos. iOS: ficha en
  `docs/proyectos/ios-por-hacer.md`.
- **«¡MARCHAR!» ya funciona con lo que sigue «Por sincronizar» (ANDROID y WINDOWS, tarjeta hz:ffa5d034:D4).** Sin internet, la ronda salía
  en cocina pero su tiempo no traía el «…», y no se podía marchar hasta que volviera la red. Ahora la tarjeta «Por sincronizar — enviado a
  cocina» va por tiempo, cada uno con su «…»: «¡MARCHAR!» imprime la hoja con el folio, los platillos, las notas y la estación de su ronda, y
  «Repetir» los copia a lo que falta por enviar. Un platillo que ya llegó a la cuenta no sale dos veces. No se marcha lo que el servidor
  rechazó ni lo que se libera por producto. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Pedidos en línea, de Uber y de Rappi en todas las impresoras de cocina (hz:d97109a2:D7).** Con dos impresoras de cocina en la
  caja y sin estaciones en el panel, la comanda sale una vez en cada una (antes, sólo en la primera). Si en una no sale el pedido en línea,
  en cualquier pantalla se ve «El pedido #17 no salió en Barra. Revisa la impresora.» con «Reimprimir» y «Entendido». «Reimprimir», también
  el de la bandeja, saca el pedido completo con «REIMPRESIÓN: revisa si ya salió» arriba. En Uber y Rappi la franja dice en qué impresora
  faltó, siempre del mismo pedido que reimprime, y «Entendido» ya no borra lo pendiente de los demás.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Una impresora de cocina apagada ya no retrasa el segundo tiempo de las demás (hz:d97109a2:D6).** Al mandar una ronda con varios
  tiempos, el POS insistía cerca de un minuto con la impresora que no contesta antes de mandar el siguiente tiempo, y las que sí sirven lo
  recibían tarde. Ahora primero manda todos los tiempos una vez y después insiste sólo con lo que faltó. En una misma impresora un
  tiempo espera al anterior mientras el POS sigue insistiendo con él, y no se repite una hoja. iOS: pendiente.
- **La entrada de efectivo sale en Caja en cuanto se confirma (ANDROID y WINDOWS, hz:b258abec:D3).** Con internet malo tardaba hasta 37
  segundos en aparecer en «Movimientos» y en el efectivo esperado, y parecía que no se había registrado. Si el aparato no pudo guardarla, o
  ya no hay caja abierta, ahora lo dice. Si la app se cierra justo al confirmar, la entrada ya no queda sólo en esa caja: sube igual.
- **Cambiar de sucursal ya no puede dejar la caja a medias (WINDOWS, hz:b258abec:D1).** Si el disco de la computadora falla, la caja queda
  completa en la sucursal anterior (con su rol, sus permisos y su hora) y sale el aviso «No se pudo guardar».
- **La comanda ya no sale dos veces cuando la impresora de cocina falla y la pantalla no contesta (D28).** En una estación
  con impresora Y pantalla de cocina, con la preparación por producto, la comanda que no salió la imprimía la libreta y, hasta
  un minuto después, otra vez como «RESPALDO». Ahora, cuando la libreta imprime la hoja (o la cajera toca «Ya la canté»), la
  copia de la pantalla se queda sin papel: sale una sola hoja y la tarjeta le sigue llegando a la pantalla cuando ésta vuelva.
  Mientras la libreta no la imprima (no pudo guardarla, la estación se quedó sin impresora, o la descartó por la hora), esa
  copia conserva su papel y rescata la hoja como hoy: nunca cero hojas. Las estaciones «sólo pantalla» no cambian. iOS: no se
  tocó (iOS va después).
- **Cupones al cobrar (D5).** Todo cupón válido salía «Cupon no valido» porque la app leía otra forma de la respuesta. Ahora se lee la real, el cupón baja el total, viaja con la venta (`couponCode`) y cuenta su uso al quedar pagada; cada rechazo dice su razón y sin red dice «Sin conexión…» y no se encola, como el premio de sellos. Requiere el SERVIDOR con `couponCode`.
- **«Por revisar» con la terminal ya libre (D19).** Una cancelación pendiente seguía diciendo «La venta se cancelará sola en cuanto conste que no se cobró» aunque la terminal ya se hubiera soltado, y sólo ofrecía «Volver a consultar». Ahora la fila dice «La terminal ya está libre, pero no consta si esta venta se cobró…» y trae «No se cobró», con la misma confirmación y la misma declaración del cobro; el mesero sin permiso teclea ahí el PIN de un gerente. Si el SERVIDOR libera, se vuelve a consultar aunque haya otra consulta en vuelo, y la orden se cancela con su barrera de siempre. La marca se guarda en la intención (lo guardado por versiones anteriores se lee igual). iOS: ficha «Terminal trabada…» en `docs/proyectos/ios-por-hacer.md`.
- **2.25.5 · POS de Windows: atajos de teclado en el cobro (pedido de un cliente de retail).** F12 Cobrar, F3 Buscar (Esc la cierra), F5 Efectivo (abre «Monto recibido» con el total: F5 otra vez cobra exacto; si tecleas lo que te dieron, F5 cobra con su cambio), F4 Cobrar con terminal (F4 otra vez = la primera terminal), Esc regresa y en «Venta terminada» es «Venta nueva»; en «¿Cómo fue tu experiencia?» F12 = Omitir. La tecla se ve en chiquito junto a su botón. En el cobro sólo las teclas F y el mouse cobran: Enter y Espacio no, porque la pistola de códigos termina cada código con Enter. Con una hoja o un aviso encima las teclas no hacen nada. Sólo Windows; Android y iPad sin cambios.
- **2.25.4 · Variantes de producto (Pro y Premium): «Camisa» con tallas S/M/L sale como UN botón.** Al tocarlo se abre una hoja para elegir la talla (o color, presentación…) y la venta guarda el producto de ESA variante, con su SKU, stock y precio; lo agotado se avisa sin impedir vender. Buscar por nombre muestra la familia una vez; escanear o buscar por SKU/código entrega la variante directo. Sin red funciona igual (el catálogo guardado conserva la familia). Un negocio sin familias ve todo como hoy. Windows: igual. iOS: igual en la 1.15.4.
- **2.25.3 · Agregar el cliente a una venta cobrada sin red ya no puede caer en OTRA venta.** Antes, para una venta en efectivo encolada, la app ligaba el cliente al «último pago del mismo importe, propina y cajero en 15 min»: con dos cafés de $100 seguidos, el cliente y su sello podían quedar en la otra venta. Ahora, si la venta ya subió, se liga con el pago exacto que le dio el servidor; si todavía no sube, no se llama al servidor y se avisa en ámbar «Esta venta aún no se sincroniza. Agrega el cliente cuando aparezca «Venta sincronizada».». Las ventas con red quedan igual. iOS: igual en la 1.15.3 (que además trae los sellos tardíos y la búsqueda de clientes en el servidor, probados en el iPad real).
- **2.25.2 · Se cobra el precio que vio el cliente (tablet con lista de precios vieja).** Si el dueño cambia un precio en el panel y la tablet todavía muestra el anterior, el cliente paga el MÁS BAJO de los dos: si subió, se respeta el que vio (si fue real en las últimas 72 h) y el panel deja «Precio anterior respetado» en Actividad; si bajó, se cobra el nuevo y la tablet avisa «Revisa el precio · {producto} bajó de precio: ahora cuesta $X. Devuelve $Y más de cambio.». Si el servidor no reconoce el precio, la tablet lo dice ANTES de cobrar («Total nuevo: $X.») y vuelve a elegir método. El descuento de cuenta se conserva fijo al corregir y el pago dividido se recalcula. La lista de precios se actualiza sola al abrir, al volver la red y cada 5 min, por detrás. Sin red la venta se manda igual con el precio que vio el cliente y nunca se rechaza; si al volver la red el precio había bajado, el gerente lo ve en «Operaciones por revisar» (con red ya no: la cajera vio el aviso). Probado en la D3 con y sin red. iOS: la misma función sale en la 1.15.2.
- **2.25.1 · «Cobro exitoso» dice si el cliente sumó su sello.** Tras cobrar una venta con cliente aparece el renglón «✓ +1 sello · N de M» (o «🎁 ¡Completó su tarjeta! Tiene un premio por cobrar»); si no sumó, dice por qué: «Ya recibió su sello de hoy», «Esta venta ya sumó su sello a otro cliente», «Pasaron más de 24 h: esta venta no suma sello» o «Esta venta no está pagada completa: no suma sello». Sale igual si el cliente venía del carrito o si se agrega después de cobrar. Sin red, la venta en efectivo con cliente dice «El sello se suma al sincronizar» y, cuando la venta sube, el renglón cambia por lo que dio el servidor (o se quita si no se puede saber); agregar el cliente sin red dice «Sin conexión: agrégalo cuando vuelva la red. Tienes 24 h para que sume el sello.» Probado en la D3 con la red apagada. iOS: otra conversación.
- **2.25.1 · Buscar cliente busca en todo el negocio.** La búsqueda ya no se limita a los clientes guardados en la tablet: la hace el servidor, dice cuántos encontró, encuentra el teléfono con o sin guiones ni espacios y el nombre con o sin acentos. Mientras el servidor contesta se ven los guardados que coinciden y una barra de carga. Sin red dice «Sin conexión: buscando sólo entre los clientes guardados en la tablet»; si el servidor falla lo dice y ya no ofrece «Crear cliente» por un cliente que quizá sí existe.
- **2.25.0 · La venta en efectivo cobrada sin red ya no se atora (Q16).** La 2.24.0 y la 2.24.1 retenían para siempre toda venta de mostrador cobrada sin red («El pago espera comprobar el precio original») y congelaban la cola del aparato. Ahora, al volver la red, se manda con lo que se cobró (misma llave y mismo `externalId`: primero la orden y luego el pago, sin duplicar), y las que ya estaban atoradas se sueltan solas. Si el precio cambió mientras no había red, el pago queda con lo cobrado y el gerente ve en «Operaciones por revisar» «Total al cobrar $X · total en el servidor $Y» (tolerancia de 1¢ por pieza para no avisar por redondeos). Probado en emulador y en la D3 apagando la red. iOS: va en la rama de Mesas40 (`codex/mesas40-outbox`), sin publicar.
- **2.25.0 · Sin red para renovar la sesión, la tablet dice «Sin conexión» y guarda el efectivo (Testarudo, 15-oct).** Antes salía «Token has expired» y la venta podía perderse. Ahora el cobro con tarjeta sin red dice «Sin conexión: el cobro con tarjeta necesita internet…», el efectivo se guarda aunque la sesión ya haya vencido y, al volver la red, se renueva la sesión una sola vez y las ventas se mandan en orden, cada una una vez. Probado en la D3 apagando la red.
- **2.25.0 · Una venta retenida ya no detiene a las demás (founder, 16-oct).** Antes, una venta retenida tapaba la cola de todo el aparato y las ventas sin red de detrás nunca subían. Ahora la retenida se queda guardada con su aviso y las demás siguen; sólo esperan las de su misma cuenta. Un error de red, de sesión o el backoff siguen deteniendo la vuelta como antes. Espejo en iOS (misma rama).
- **2.24.1 · «Cobro sin confirmar» se limpia solo (D2, mesas40).** La pantalla vuelve a preguntarle al servidor cada 5 s por el mismo camino de «Volver a consultar» (sólo lee, nunca cobra; sin red deja la pantalla como está). Probado en la D3: al volver la red se limpió en menos de 1 s sin tocar nada. iOS: pendiente.
- **2.24.1 · El ticket de una mesa dice quién atendió y «Mesa N» (D4, mesas40).** «Atendió» es el mesero dueño de la cuenta (no hereda el de otra cuenta ni uno cuya asignación se quitó); el pago queda a nombre de quien cobra; «Tipo: Mesa N»; el renglón es «Cuenta Mesa N». La reimpresión dice «Mesa N» con el servidor que manda el tipo y la mesa. iOS: pendiente.
- **2.24.1 · Topes de captura (D5, mesas40).** El teclado del importe compara el importe RESULTANTE con el tope ($1,000,000.00) y la nota rápida no pasa de 200 caracteres. iOS: pendiente.
- **Mesas y el hub LAN ya no se regalan en planes que no los incluyen.** `TABLE_SERVICE` (PRO) y `OFFLINE_LAN_HUB` (PREMIUM) no estaban en el mapa de planes y un código ausente se permite en cualquier plan: un negocio FREE veía el plano de mesas (y el servidor le rechazaba cada acción) y el hub LAN arrancaba en todos. Ahora FREE ve «Servicio de mesas · plan PRO» y el hub LAN sólo corre en Premium. Exentos y plan desconocido siguen igual (en prod, los 5 negocios con mesas son exentos). Una prueba barre el código y falla si alguien consulta al plan un código que no esté en el mapa. Espejo exacto en iOS.
- **La duda de una venta ya no frena la tarjeta de las demás (founder, 25-sep: «ninguna duda apaga la terminal»).** El cobro pendiente con terminal pasa de una llave única a una LISTA (`PendientesDeTarjeta`), escrita ANTES del POST, que sobrevive a matar la app y a actualizarla (hereda la llave vieja). La MISMA venta con un pendiente espera («Quedó un cobro sin confirmar de esta venta.»); OTRA venta cobra y avisa al instante con una línea ámbar. Si ese cobro SÍ pasó, se dice («El cobro de $X de otra venta SÍ pasó…») durante 10 min, igual que las dudas, y nunca traba nada. Positivo gana a cualquier negativo tardío. Espejo exacto en iOS.
- **Sin internet, elegir terminal ya no es un error rojo:** dice «Sin conexión: el cobro con tarjeta necesita internet. Cobra en efectivo o espera a que vuelva la red.» y conserva los avisos (un 503 real sigue siendo error del servidor). Cuando la terminal está ocupada se muestra lo que ella dice («La terminal tiene otro cobro en curso…») en vez de «El cobro fue rechazado». En mesas, «El cobro anterior sí se había realizado» ya no se traga en silencio.
- **Reembolsar «sin tocar la propina» ya no ofrece un importe que el servidor rechaza.** El máximo de la hoja INCLUÍA la propina aunque la casilla «Incluir propina» estuviera apagada: con $200 + $20 el cajero dejaba $220, la app mandaba `tipRefundCents = 0` y el servidor contestaba «Sale portion of refund exceeds original sale amount» (Testarudo, 17-sep: cinco 400 seguidos y el reembolso salió 4.7 h después por otro camino). Ahora, con la propina apagada, el tope y «Disponible» son sólo la VENTA restante (`remainingRefundableSale`, que el servidor manda ya descontadas las devoluciones previas; con un servidor anterior, disponible − propina), y al apagar la casilla un importe que ya no cabe se recorta al tope — lo que cabe no se toca. Los artículos siempre son venta. Reglas puras en `RefundSubmitRules.kt`, con pruebas; espejo exacto en iOS.
- **«Cancelar» un cobro con terminal ya no deja la venta huérfana.** Antes el POST de cancelación a la terminal y el DELETE de la orden salían A LA VEZ: cuando el borrado llegaba primero, el servidor contestaba 409 «hay un cobro en curso», el aviso se perdía en un toast sobre una pantalla que ya se había ido, y la cuenta quedaba abierta para siempre — medido en producción el 11-sep. Ahora «Cancelar» tiene UNA semántica: se cancela el COBRO y, sólo cuando consta que no se cobró, se cancela la ORDEN **si la creó este mismo flujo** (la cuenta de una mesa o la de un split que ya existía jamás se borran). La intención se guarda en el aparato ANTES de tocar la red y la reproduce un coordinador que sobrevive a que el cajero salga, a cerrar sesión, a cambiar de sucursal y a que la app muera; si no se puede guardar, no sale ninguna petición y la pantalla lo dice.
- **La cancelación dice en qué va, y nunca miente.** «Cancelando el cobro…» mientras se pide; «Cancelación pendiente» (ámbar, nunca rojo) cuando la terminal todavía no confirma, con «Volver a consultar» y «Salir (queda pendiente)» — salir no borra nada y la cancelación sigue sola. Sin red lo dice con todas sus letras. Lo que queda pendiente se ve FUERA del cobro: banner ámbar «Cancelaciones pendientes: N» y su sección en la hoja de pendientes.
- **Si la terminal SÍ cobró el cobro que se pidió cancelar, la venta queda pagada y se dice** («La terminal sí cobró este pago: la venta queda pagada»). La orden jamás se borra en ese caso, y si nadie estaba mirando, el cobro queda cargado en la llave durable para que la próxima venta lo muestre.
- **Cancelar mientras se crea la orden ya no manda el cobro.** El toque llegaba antes de que la orden existiera y, cuando volvía la creación, el cobro salía igual a la terminal sin nadie mirando; ahora no se envía y esa orden recién nacida se cancela por la vía durable. Lo mismo en efectivo: el pago ya no se registra contra una venta que el cajero dio por cancelada.
- **Un rechazo de admisión que nombra a ESTA solicitud ya no deja la tablet esperando a una terminal que nunca recibió nada.** `TERMINAL_NOT_CONNECTED`, `TERMINAL_NO_SOCKET`, `TERMINAL_NOT_IN_VENUE`, `ORDER_CANCELLED_NO_NEW_CHARGE`, `ORDER_ALREADY_PAID` y `ORDER_NOT_FOUND` correlacionados por `details.requestId` sueltan la llave y dicen que el cobro NO se envió; sin correlación se sigue consultando, como hasta hoy. Y un `503 TERMINAL_PAYMENT_ADMISSION_RETRY` se reintenta con el MISMO `requestId`, conservando la llave.
- **El DELETE de una orden se lee de verdad:** el 409 con el cobro que bloquea, la cuenta con dinero, la que ya no existe, el 4xx de un túnel caído y un 5xx dejaron de ser todos «Error al cancelar orden». En mesas, anular, anular en masa y fusionar con un cobro de tarjeta vivo dicen qué hacer: «Hay un cobro con tarjeta en curso para esta cuenta: cancélalo o espera a que termine» — también en la cuarentena, cuando la anulación se encoló sin red.
- **Una terminal OCUPADA ya no deja a la tablet atorada en «Cobro sin confirmar».** Cuando el servidor rechaza CREAR el cobro con `409 TERMINAL_BUSY` y nombra a OTRA solicitud como la que ocupa la terminal, este intento nunca existió: nada viajó a la terminal y ninguna tarjeta pudo cobrarse con esta llave. Antes se leía como «no sé si se cobró», la llave durable quedaba armada, el GET del estado contestaba 404 para siempre y la tablet se quedaba bloqueada por un cobro que jamás se envió (Testarudo, 10-sep, con la PAX atorada). Ahora se libera la llave y se dice qué la ocupa —«Terminal ocupada: otro cobro de $X hace N min (aparato)»— y, con todas sus letras, que ESTE cobro no se envió, para que elegir otra terminal sea seguro. 🔴 La correlación es la garantía, no el código: un `TERMINAL_BUSY` que nombre a esta MISMA solicitud, o que no nombre a nadie (server viejo), sigue tratándose como incertidumbre; y un 409/404 sin código sigue mandando a consultar el estado, nunca a concluir «no se cobró».
- El aviso de un cobro sin confirmar de una venta anterior ya no repite dos veces «Estamos confirmando el cobro…» (el prefijo se COMPONE con la instrucción en vez de copiarla).
- **El ticket de efectivo imprime el dinero REAL: «Recibido» y «Cambio».** Antes, el cambio que la app había calculado bien (recibido − total) se sustituía por el `changeCents` del servidor, que significa otra cosa — lo que sobró del importe ENVIADO sobre el saldo de la orden — y en un cobro normal vale siempre 0. Con el cambio en 0, el recibo deducía el recibido como `total + cambio` e imprimía el TOTAL como si fuera el billete del cliente: en Testarudo (10-sep) el cliente entregó $550 sobre $544.50 y el ticket dijo «Recibido: $544.50», sin renglón de cambio. Afectaba a TODA venta en efectivo con productos; la venta rápida nunca consultó ese campo, por eso ahí sí salía bien. Ahora el cambio es `recibido − lo que de verdad se cobró` (fórmula que también cubre el caso de otra caja moviendo la orden) y el recibo imprime el monto que tecleó el cajero. El ticket cuadra consigo mismo: Recibido − Cambio = TOTAL.
- **«Ya pagó de otra forma» avisa antes de quitar la propina (ANDROID y WINDOWS, hz:a029cb6b:D27).** Con propina, una forma de pago del
  negocio «sin propina» se registraba al primer toque y la propina se borraba sin decirlo. Ahora su renglón dice «Sin propina: se registran
  $100.00» y, al tocarla, sale «Esta forma de pago no lleva propina» con «Elegir otra forma» (conserva la propina) y «Registrar $100.00 sin
  propina». Además, con un cupón, una promoción o un premio, la propina quitada ya no se queda sumada como venta. Sin propina no cambia
  nada. Y con un premio de varios productos, si el total cambió, el carrito también dice que el vale que entra al cajón sigue sin
  registrarse. iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **Mesas sin red dice la verdad (ANDROID y WINDOWS, tarjetas hz:95925cb6:D12 y D16).** Sin internet, un descuento del catálogo o un cobro
  por servicio dice en gris «Se aplicará al sincronizar» en vez de «aplicado» en verde. Y cancelar, asignar, dar de cortesía, mover o unir
  varias mesas enseña «Procesando 1 de 2…»: si el servidor no contesta, la primera espera ~10 s y las demás se guardan de una vez.
  iOS: ficha en `docs/proyectos/ios-por-hacer.md`.
- **La ruedita de los botones que están trabajando ya se ve (ANDROID y WINDOWS, hz:23ae0a89:D4).** «Iniciar sesión» y los botones
  principales, «Validar» un referido, «Guardar» un producto y «Procesar reembolso» se quedaban grises y aparentemente vacíos: la
  ruedita iba del color del botón prendido. Ahora va del color del texto apagado. iOS: no aplica (es un color de Compose).

## [2.18.2] - 2026-09-08

### Fixed
- Descartar un conteo deja el borrador y la cancelación pendiente en UNA sola escritura (antes, si la app moría entre las dos, el conteo se quedaba abierto en el servidor).
- Confirmar espera a que termine cualquier envío en vuelo (un envío lento ya no puede sellar una cantidad vieja); mientras dice «Confirmando…» no se puede editar ni salir.
- Al retomar, una línea que el servidor ya reconoció cede ante una corrección hecha desde otro aparato; sólo lo pendiente de este aparato gana.
- «Sin conexión» mira si el servidor responde, no sólo si hay WiFi.
- El conteo queda atado a su sucursal: cambiar de sucursal a media captura no manda nada a la sucursal equivocada.
- Si otro aparato cerró el conteo, «Confirmar» lo dice con claridad (antes salía un error genérico).
- Una cancelación pendiente contra un servidor sin la ruta de cancelar se conserva y se reintenta (antes se daba por hecha).
- **El conteo de inventario ya no se pierde.** Lo contado se guarda en el aparato en cada línea (antes vivía sólo en memoria hasta «Confirmar»: salir, cerrar la app o quedarse sin red lo borraba, y al retomar el servidor estaba vacío — caso Mindform, 7-sep). Con red, el avance viaja al servidor conforme se cuenta.
- Al salir de un conteo se pregunta «¿Qué hacemos con este conteo?» — Guardar el avance · Descartar el conteo · Seguir contando. El botón BACK del sistema también pregunta.
- Retomar un conteo se para en la primera línea sin contar y conserva lo que se contó en este aparato aunque otro haya contado otras líneas.
- En un conteo cíclico, contar un artículo ya NO marca los demás como contados (todas las líneas compartían un id vacío).
- Retomar un conteo cíclico ya creado en el servidor ya no crea un segundo conteo.
- Sin conexión, la banda ámbar dice cuántas líneas quedaron guardadas en el aparato; al volver la red salen solas.
- Si otro aparato cerró o canceló el conteo, se avisa y lo contado aquí se conserva para consulta.
- El mensaje de «tienes un conteo sin terminar» ahora se ve también desde el detalle de un conteo.

### Added
- Tarjeta «Conteo sin terminar en este aparato · X de N contados» con «Continuar» en la lista de conteos.
- La lista muestra «En progreso · X de N contados» (dato del servidor).
- Descartar un conteo completo lo cancela en el servidor (con cola si no hay red).
- 🔴 Requiere el servidor con la fase 1 del conteo (cancelar, `countedAt`, `summary`) desplegado ANTES de instalar esta versión: sin él, «Descartar el conteo» no puede cancelar en el servidor.

## [2.18.1] - 2026-09-06

> Publicada a Play en dos builds con el mismo nombre: **(37)** trae sólo los arreglos de caja de
> abajo; **(38)**, subida el 6-sep por la noche, añade además el renombre de modos y el conteo
> sospechoso listados aquí. El `versionCode` lo calcula la CI contra Play, así que el nombre no
> cambió.

### Added
- **Los modos del punto de venta se llaman como el mercado**: Retail → **Mostrador**, Restaurante →
  **Mesas**, Reservas → **Citas**. Sólo cambia la etiqueta: el modo que cada aparato tenía guardado
  no se mueve. Y el giro del negocio ahora **sugiere** un modo en el selector («Sugerido para tu
  giro») sin cambiarlo por su cuenta — un negocio con giro de restaurante que cobra en mostrador
  sigue abriendo en Mostrador.
- **Al cerrar la caja, si el conteo coincide con el dinero que ya se sacó** (los retiros del día, o
  todo lo cobrado en efectivo), la app pregunta una vez si contaste lo que quedó DENTRO del cajón.
  Es una pregunta, no un bloqueo, y no revela el esperado: el conteo sigue siendo ciego.

### Fixed
- **🔴 Al reconectar, la caja abierta sin red ya no mete su dinero en la caja de otro aparato.** Si otro aparato abrió la caja del negocio mientras la tablet estaba sin red, la tablet adoptaba esa caja como propia y le colgaba sus movimientos previos (un retiro de $50 hecho antes de que esa caja existiera aparecía como faltante en la caja del otro). Ahora «¿es mi caja?» se decide con la identidad (la llave de la apertura), no con el id local: una caja ajena sólo recibe lo ocurrido mientras estuvo abierta, nunca el cierre ni la apertura, y lo que queda fuera se marca en Caja («Ya lo vi») en vez de reintentarse para siempre.
- **El corte ya no pierde un centavo por renglón**: el desglose por método redondea en vez de truncar (2.30 salía como 2.29).

## [2.18.0] - 2026-09-05

### Added
- **Turno de caja del NEGOCIO**: la pantalla de Caja dice «Turno de caja» y muestra quién lo abrió y desde qué aparato; abrir la caja crea o liga el turno del negocio en el servidor (ya no es de la persona), y cualquier cobro cae dentro de ese turno aunque lo haga otra persona.
- **Cierre del día accionable**: cada pendiente (cuentas abiertas, caja, checador) navega a resolverlo; la lista de pedidos gana el filtro «Abiertas» y se abre ya filtrada.
- **Apertura de caja sin red DURABLE**: la apertura entra a la cola antes de tocar la red, sobrevive a matar la app, se reproduce SOLA al volver la red y ANTES que los cobros (cobro rápido y mesas), una sola vez, y la caja del servidor conserva la hora real y una llave idempotente.
- **Barrera con voz y tope**: si la apertura no llega al servidor, los cobros esperan y la app lo dice; a los 30 minutos con red (un 500 cuenta como «llegó») se sueltan con aviso; backoff de 30 s entre reintentos.

### Fixed
- Una apertura ligada a la caja ya abierta del negocio ya no se pinta como «adoptada» cuando es la propia; el aviso de adopción sale al abrir la caja, no al volver a entrar.
- El retiro encolado por versiones anteriores ya no se pierde al actualizar; la caja que sólo existe en el aparato lo dice.

### Added
- **Loader y splash de marca Avoqado**: las cargas bloqueantes ahora dibujan el isotipo desde la semilla y hacen crecer el trazo verde desde el pico inferior. El arranque nativo muestra la semilla de inmediato y Compose continúa la animación sin cambiar el flujo de navegación; los spinners compactos de botones y paginación permanecen nativos. Incluye modo sin movimiento para accesibilidad.

### Fixed
- **Bottom navbar tabs ahora se actualizan al cambiar de role sin force-stop**: tras logout → login con otro role (ej. ADMIN → WAITER), el navbar quedaba con los tabs del role anterior. Tap en un tab no permitido (Inventario para WAITER) crasheaba con `IllegalArgumentException: Navigation destination route=inventory cannot be found`. Causa: `AppState.visibleTabs` combinaba solo `_reservationsEnabled` y `_venueMode`; cuando esos valores no cambiaban entre sesiones, `StateFlow` (distinct-by-equality) no re-emitía aunque `roleManager.role` ya reportaba el nuevo role. Fix: agregar `_roleVersion: MutableStateFlow<Int>` al combine y bump en `refreshTabs()` (ya llamado desde `onLoginSuccess()`). Archivo: `app/src/main/java/com/avoqado/pos/auth/presentation/AppState.kt`.
- **Venue-switch ahora recomputa tabs**: al cambiar de venue desde Más → Sucursal a otro con role distinto, `MoreMenuViewModel.switchVenue()` actualizaba `secureStorage.userRole` pero no notificaba a `AppState`, dejando los tabs del venue anterior. Fix: `switchVenue(venue, onSwitched)` ahora acepta un callback que `MoreMenuScreen` cablea a `onTabsShouldRefresh` (= `appState.refreshTabs()`). Archivos: `MoreMenuViewModel.kt`, `MoreMenuScreen.kt`.

## v2.2.0 — 2026-04-29

### Reservations Phase 1 — agenda de turno

- Nuevo tab Calendario condicional (visible cuando `featureFlags.reservations` está activado y modo Reservas seleccionado).
- Onboarding "Activar reservas" desde Más → tap → activación gratuita.
- Mode switcher device-local: Estándar / Reservas.
- Vista Día con WeekStrip + grid 24h + línea roja de hora actual + bloques por reserva.
- Vista Semana con grid 7 columnas.
- Pantalla de lista con tabs Hoy / Pendientes / Confirmadas / No-show / Todas + búsqueda.
- Pantalla de detalle (full-screen modal) con acciones: Confirmar, Check-in, Completar, No-show, Reagendar, Cancelar.
- Bottom sheets para Cancelar (con motivo opcional) y Reagendar (date+time picker venue-tz aware).
- Settings sheet del calendario: filtros de estado + show cancelled.
- Cola offline con retrier al recuperar conexión + banner con conteo de pendientes.
- Permisos `reservations:read|create|update|cancel` (capability decoder listo; wiring JWT pendiente para v2.2.1).
- Toda la fechita pasa por `VenueDateTimeFormatter` (regla de v2.1.1 respetada).

### Pendiente para v2.2.1
- Push notifications canal `reservations` con deep-link a detalle (handler implementado, FCM service wiring pendiente).
- Strings centralizados en res/values-es/strings_reservations.xml (actualmente inline).
- Smoke test E2E + screenshots de la build.
