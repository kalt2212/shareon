# Guiones Maestro: abrir y descargar

Comprueban en un emulador que ShareOn abre la vista previa de una imagen y que la descarga llega entera. Maestro maneja la pantalla; `ejecutar.sh` compara la copia con el PNG de origen mediante SHA-256.

**Solo datos ficticios y solo emulador. Nunca un dispositivo físico:** `preparar` borra los datos de la app y `descargar` deja archivos en el almacenamiento.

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
| `SUFIJO` | fecha, hora y número de proceso |
| `JAVA_HOME` | JDK 17 de Homebrew |
| `ANDROID_HOME` | `/opt/homebrew/share/android-commandlinetools` |
| `ADB` | `$ANDROID_HOME/platform-tools/adb` |
| `MAESTRO` | `maestro`, buscado en el `PATH` |

`PNG_ORIGEN` tiene que ser el mismo archivo que sirve el WebDAV, con el nombre `imagen-ficticia-adr67.png`. Es obligatorio en los tres flujos. La etiqueta y `SUFIJO` solo admiten letras sin tilde, números y guiones.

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
```

Cada descarga se guarda como `copia-adr67-<etiqueta>-<sufijo>.png`. El guion no borra ninguna copia. Los registros y las capturas quedan en `build/maestro`, que git ignora.

## Códigos de salida

| Código | Significado |
|---|---|
| 0 | Correcto; en `descargar`, además, la huella es igual |
| 2 | Argumentos o `SUFIJO` no válidos |
| 3 | Falta el PNG de origen, `adb` o Maestro, o no se pueden crear los registros |
| 4 | No se pudo consultar el dispositivo. No significa que la copia no exista |
| 5 | El destino ya existe; Maestro no se abre |
| 6 | Maestro ha fallado |
| 9 | La copia falta, está vacía, está repetida o tiene otra huella |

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

- Cubre un PNG por WebDAV local. No cubre otros protocolos, archivos grandes ni dispositivos físicos.
