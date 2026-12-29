# Guiones Maestro

Comprueban en un emulador que ShareOn abre la vista previa de una imagen y que la descarga llega entera. Maestro maneja la pantalla; `ejecutar.sh` compara la copia con el PNG de origen mediante SHA-256.

| Guion | Qué comprueba |
|---|---|
| `preparar` | Crea la conexión WebDAV ficticia |
| `abrir` | Vista previa de una imagen |
| `descargar` | Descarga de un archivo, con la huella igual |
| `seleccion` | ADR-121: marcar varios archivos, Cancelar en la confirmación de borrado, descargarlos, cancelar una descarga en curso, parar un borrado con una carpeta a medias y borrarlos. Después se compara lo que queda en el servidor y en el dispositivo |
| `region-s3` | ADR-120: aviso con la región correcta cuando la de la conexión no coincide, y carpeta abierta al corregirla. De paso, `sin-nubes.yaml` comprueba que el menú de protocolos no ofrece Dropbox, Google Drive, OneDrive ni Box en una app compilada sin sus claves |
| `horizontal` | ADR-113: en horizontal y con la barra de tres botones a un lado, los menús se abren y ningún botón queda bajo la barra (`barras.py` mide los marcos) |

CircleCI los pasa todos en Android 14 (`.circleci/config.yml`), en `android` y en las ramas con el número de un ticket (`adr-128-...`, `fix/adr-128-...`). Cada pasada gasta créditos del plan gratuito: agrupa los cambios antes de subirlos.

## En CircleCI

`ci.sh` rodea a `ejecutar.sh` para no confundir un fallo del emulador con uno de la app:

- **Espera.** Antes de instalar y antes del primer guion, espera a que el emulador tenga la CPU desocupada y cierra los avisos del sistema, como «System UI isn't responding». Los avisos de la propia app no se cierran.
- **Causa y reintento.** Cada fallo deja en el registro y en `causas.txt` una línea `CAUSA <guion>: EMULADOR…` o `APP…`. Solo se repite, una vez, el guion con una prueba de fallo del emulador: un aviso del sistema en pantalla, el controlador de Maestro que no arranca o adb sin respuesta. Sin esa prueba, o si la app se cerró o dejó de responder, sale en rojo sin repetirse.
- **Sin cambios en la app.** Si desde el último antecesor en verde solo cambian `web/`, `docs/`, archivos `.md`, `scripts/play_release.py` o su prueba, el trabajo acaba en verde en segundos, sin compilar ni abrir el emulador. El control `ci/circleci: qa-android` aparece igual, porque `play_release.py publish` lo exige en el commit exacto. Repetir a mano un commit que ya pasó sí lo prueba entero.

`bash maestro/test-ci.sh` prueba `ci.sh` sin emulador.

**Solo datos ficticios y solo emulador. Nunca un dispositivo físico:** `preparar` borra los datos de la app, `descargar` y `seleccion` dejan archivos en el almacenamiento y `horizontal` deja puesta la barra de tres botones.

## Requisitos

- macOS con `python3`, JDK 17, `adb` y Maestro (probado con 2.13.0).
- Un emulador arrancado y desbloqueado, con API 33 o posterior para fijar el idioma como se indica abajo.
- Un servidor WebDAV local, por ejemplo WsgiDAV.
- El APK de pruebas instalado. El valor por defecto, `app.shareon.qa`, es un identificador de pruebas que evita borrar los datos de una app real; el `applicationId` de este repositorio es `app.shareon`. Para un APK construido desde aquí, usa `APP_ID=app.shareon`.

## Variables

| Variable | Valor por defecto |
|---|---|
| `SERIAL` | `emulator-5554` |
| `APP_ID` | `app.shareon.qa` |
| `DAV_URL` | `http://10.0.2.2:8088` (el Mac visto desde el emulador) |
| `PNG_ORIGEN` | `build/maestro/dav/imagen-ficticia-adr67.png`, en la raíz del repositorio |
| `LOTE` | `build/maestro/dav-lote`: carpeta del segundo WebDAV. `seleccion` escribe y borra en ella |
| `LOTE_PUERTO` | `8089`: puerto de ese WebDAV en esta máquina |
| `LOTE_PASO` | `8091`: puerto de `borrado-lento.py`, que `ejecutar.sh` arranca y cierra. La app entra por él |
| `S3_CLAVE`, `S3_SECRETO` | ninguno: claves inventadas del servidor S3 de prueba. Nunca unas reales |
| `S3_SERVIDOR` | `10.0.2.2:8090` |
| `S3_BUCKET`, `S3_ARCHIVO` | `qa-bucket`, `archivo-ficticio.txt` |
| `S3_REGION`, `S3_REGION_MALA` | `eu-west-1`, `us-east-1` |
| `SUFIJO` | fecha, hora y número de proceso |
| `JAVA_HOME` | JDK 17 de Homebrew |
| `ANDROID_HOME` | `/opt/homebrew/share/android-commandlinetools` |
| `ADB` | `$ANDROID_HOME/platform-tools/adb` |
| `MAESTRO` | `maestro`, buscado en el `PATH` |

`PNG_ORIGEN` tiene que ser el mismo archivo que sirve el WebDAV, con el nombre `imagen-ficticia-adr67.png`. Es obligatorio en todos los guiones. La etiqueta y `SUFIJO` solo admiten letras sin tilde, números y guiones.

## Orden

Desde la raíz del repositorio:

```bash
# 1. PNG ficticio y WebDAV local (deja el servidor en otra terminal)
mkdir -p build/maestro/dav
python3 maestro/png.py build/maestro/dav/imagen-ficticia-adr67.png
wsgidav --host 127.0.0.1 --port 8088 --root build/maestro/dav --auth anonymous --no-config

# 2. Conexión ficticia: una vez por instalación
maestro/ejecutar.sh preparar prep

# 3. Idioma: se fija fuera de los guiones, que aceptan inglés (en-US) y español (es-ES)
adb -s emulator-5554 shell cmd locale set-app-locales app.shareon.qa --user 0 --locales es-ES

# 4. Guiones
maestro/ejecutar.sh abrir es1
maestro/ejecutar.sh descargar es1
maestro/ejecutar.sh horizontal es1
```

`seleccion` necesita un segundo WebDAV que permita borrar y vaya despacio, y `region-s3` un servidor S3 que compruebe la región. Los comandos de rclone y VersityGW están en el paso "Maestro flows" de `.circleci/config.yml`.

Cada descarga se guarda como `copia-adr67-<etiqueta>-<sufijo>.png`. El guion no borra ninguna copia. Los registros y las capturas quedan en `build/maestro`, que git ignora.

## Códigos de salida

| Código | Significado |
|---|---|
| 0 | Correcto; en `descargar`, además, la huella es igual |
| 2 | Argumentos o `SUFIJO` no válidos |
| 3 | Falta el PNG de origen, `adb`, Maestro o las claves S3 ficticias, o no se pueden crear los registros o los archivos |
| 4 | No se pudo consultar el dispositivo. No significa que la copia no exista |
| 5 | El destino ya existe; Maestro no se abre |
| 6 | Maestro ha fallado |
| 9 | La copia falta, está vacía, está repetida o tiene otra huella; en `seleccion`, no queda lo esperado; en `horizontal`, hay un botón tapado |

La búsqueda recorre `/sdcard` salvo `Android/data` y `Android/obb`, las carpetas privadas de las apps.

## Tres fallos esperados

Con los pasos 1 y 2 hechos. Si los repites en el mismo emulador, cambia los sufijos.

**1. Copia anterior correcta y descarga incompleta.** El servidor entrega el PNG cortado; la copia anterior no debe contar.

```bash
SUFIJO=previa maestro/ejecutar.sh descargar fallo1        # 0
cp build/maestro/dav/imagen-ficticia-adr67.png build/maestro/completa.png
head -c 300 build/maestro/completa.png > build/maestro/dav/imagen-ficticia-adr67.png
PNG_ORIGEN=build/maestro/completa.png SUFIJO=cortada maestro/ejecutar.sh descargar fallo1
cp build/maestro/completa.png build/maestro/dav/imagen-ficticia-adr67.png   # restaurar
```

Esperado en la segunda descarga: código 9 y `huella DISTINTA` de `copia-adr67-fallo1-cortada.png`.

**2. Origen distinto.** El PNG de origen no es el que sirve el WebDAV.

```bash
{ cat build/maestro/dav/imagen-ficticia-adr67.png; printf x; } > build/maestro/otro.png
PNG_ORIGEN=build/maestro/otro.png SUFIJO=origen maestro/ejecutar.sh descargar fallo2
```

Esperado: código 9 y `huella DISTINTA`.

**3. Destino ya existente.**

```bash
SUFIJO=repetido maestro/ejecutar.sh descargar fallo3      # 0
SUFIJO=repetido maestro/ejecutar.sh descargar fallo3
```

Esperado en la segunda: código 5 y `ya existe`, sin abrir Maestro y con la primera copia intacta.

## Límites

- Cubre WebDAV local y, de S3, solo el aviso de región. La selección múltiple no se prueba aquí por SFTP, FTP, SMB ni S3.
- Sin nubes, solo mira el menú de protocolos en inglés o español, con el APK de depuración. No cubre otros protocolos, archivos grandes ni dispositivos físicos.
- `horizontal` prueba un solo sentido de giro, con la barra a la derecha.
