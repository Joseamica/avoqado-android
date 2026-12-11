# Licencias del módulo `lector4500`

## El protocolo del lector (este módulo)

`src/main/kotlin/com/avoqado/lector4500/` es una adaptación a Kotlin del driver `uru4000` de **libfprint**
(<https://gitlab.freedesktop.org/libfprint/libfprint>, archivo `libfprint/drivers/uru4000.c`): cómo se enciende el
DigitalPersona U.are.U 4500, qué registros y modos usa y cómo se descifra su imagen.

- libfprint se distribuye bajo la **GNU Lesser General Public License, versión 2.1 o posterior** (LGPL-2.1-or-later),
  con el aviso de copyright de sus autores en ese archivo.
- Por derivar de ese código, **este módulo se distribuye bajo la misma licencia, LGPL-2.1-or-later**. Texto completo:
  <https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html>.
- Vive en su propio módulo de Gradle (su propio `.jar`) para que se pueda leer, cambiar y reemplazar por separado del
  resto del POS. Su código fuente es público, en este repositorio.

`src/test/resources/grabacion/` (`capture.pcapng` y `capture.png`) es la grabación USB pública de un 4500 que libfprint
usa en sus pruebas (`tests/uru4000-4500/`), con la misma licencia. No trae datos de ningún cliente.

## usb4java (`org.usb4java:usb4java:1.3.0`)

Licencia **MIT** (<https://github.com/usb4java/usb4java/blob/master/LICENSE.md>). Se usa sin modificar.

## libusb (dentro de `org.usb4java:libusb4java:1.3.0:win32-x86-64`)

- `libusb4java` (el puente JNI, licencia MIT: <https://github.com/usb4java/libusb4java>) trae **libusb**
  (<https://libusb.info>, **LGPL-2.1-or-later**) compilada dentro de un solo archivo nativo, `libusb4java.dll`.
- Ese archivo va tal cual sale de Maven Central, **sin modificar**, y el POS lo carga aparte al arrancar (no se enlaza
  con nuestro código). Se puede reemplazar por otra compilación de libusb4java/libusb cambiando ese `.jar`.
- Código fuente: <https://github.com/libusb/libusb> y <https://github.com/usb4java/libusb4java>.
