<p align="center">
  <img src="docs/media/social-preview.png" alt="ShareOn: one Android file client for SMB 3, SFTP, FTPS, WebDAV and S3, manageable from your MDM" width="640">
</p>

# ShareOn for Android

Browse your NAS from your Android phone and sync folders in either direction. Automatic sync requires an unmetered network and only runs when the battery is not low. ShareOn connects to SMB 3, SFTP, FTPS, FTP, WebDAV and S3. Android Enterprise admins can configure connections and restrict protocols through MDM.

[Google Play](https://play.google.com/store/apps/details?id=app.shareon) · [Website](https://shareon.securecontacts.app/en/) · [Español](#shareon-para-android) · [Build](#build-from-source) · [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md)

[![CI](https://github.com/kalt2212/shareon/actions/workflows/ci.yml/badge.svg)](https://github.com/kalt2212/shareon/actions/workflows/ci.yml)
![Android 8+](https://img.shields.io/badge/Android-8%2B-blue?logo=android)

## Try it with your NAS

1. Connect your phone to the same Wi-Fi network as your NAS.
2. Tap **Add connection**, choose **SMB** and enter your server and share details. Tap **Save**, then open the connection.
3. Open a photo to preview it. To copy a folder to your phone, open that folder, tap **⋮ → Sync this folder**, choose **Server → device** and select an empty local folder for your first sync.

If the same path already contains different files on the phone and server, the first sync reports a conflict and leaves both copies untouched, even in one-way mode. The same applies when both copies change after a sync. Deletions do not propagate.

If a managed connection is missing, open **Diagnostics**. When your administrator allows changes, select **Restore hidden connections** to see previously hidden entries and any reason they are blocked.

## Build from source

Install JDK 17 and Android SDK Platform 36. Use the Gradle wrapper on the default branch (`android`).

```bash
git clone https://github.com/kalt2212/shareon.git
cd shareon
./gradlew :core:test :app:testDebugUnitTest :app:lintDebug
```

[CI](.github/workflows/ci.yml) runs the same checks. Integration tests skip unavailable local servers. See [Contributing](CONTRIBUTING.md) for the SMB setup.

To install a debug build, start an emulator or connect a device with USB debugging enabled. Use Android 8.0 (API 26) or later.

```bash
./gradlew :app:installDebug
```

Then open ShareOn and add a connection. To configure cloud providers (Dropbox, Google Drive, OneDrive, Box), register your own OAuth apps as explained below. Copy [oauth.properties.example](oauth.properties.example) to `oauth.properties` in the project root and edit the local copy. Git ignores `oauth.properties`. Run `./gradlew :app:installDebug` again to install the app with the updated settings.

- [Sync engine](core/src/main/kotlin/app/shareon/core/Sync.kt) · [Conflict tests](core/src/test/kotlin/app/shareon/core/SyncEngineTest.kt) · [Managed settings](app/src/main/res/xml/app_restrictions.xml) · [Changelog](CHANGELOG.md)
- License: [MIT](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES.md)

## Audit privacy

With `audit_include_paths=false`, ShareOn sends hashes of operation paths in `path` and `target` when present. The `share` field still contains the share or base folder configured for the connection in plain text. With SFTP, FTP, WebDAV and cloud services, that folder can be a path. For example, if the base is `/equipos/persona-017`, the collector can read that value even when operation paths are hidden. This option does not anonymize the event.

Auditing also covers employee-created connections, which are allowed by default, and company connections employees can edit when `lock_connections` is off. In both cases, the base folder is sent in plain text and may identify a person. If IT needs to control all base folders, turn off `allow_user_connections` and keep `lock_connections` on before enabling auditing.

The rest of this document is in Spanish.

---

# ShareOn para Android

Conecta el móvil a un NAS o servidor, abre archivos y sincroniza carpetas en uno o ambos sentidos. ShareOn admite SMB 3, SFTP, FTPS, FTP, WebDAV y S3. Puedes añadir conexiones desde la app o recibirlas mediante Android Enterprise. La sincronización automática se programa cada seis horas y requiere una red sin límite de datos y batería suficiente.

[Web de ShareOn](https://shareon.securecontacts.app/) · [Compilar](#compilar) · [Estructura](#estructura) · [Configuración gestionada](#configuración-gestionada) · [Límites conocidos](#límites-conocidos)

Paquete `app.shareon`. Android 8.0 o posterior. Interfaz en español e inglés con Kotlin y Jetpack Compose.

## Transferencias FTP y FTPS

El servidor debe indicar el tamaño actual con `SIZE` en modo binario. Cero es un tamaño válido.
El tamaño de `LIST` puede estar desactualizado y por sí solo no confirma una copia.
Para subir, ShareOn necesita crear y consultar un temporal en la misma carpeta, comprobar su tamaño
y publicarlo con `RNFR` y `RNTO`. Algunos servidores permiten crear archivos nuevos y rechazan
sustituir uno existente. ShareOn conserva el anterior sin borrarlo primero. Si el servidor oculta el
temporal, informa de un enlace o no permite confirmar el tipo, prueba otro nombre o carpeta.
Los permisos del archivo publicado pueden ser los del temporal.

Si se pierde la respuesta al renombrar, comprueba el destino antes de reintentar. Una interrupción
puede dejar temporales `shareon-ftp-<UUID>.part` o, en versiones anteriores, `.shareon-ftp-<UUID>.part`.
ShareOn omite esos dos patrones exactos del listado. Antes de retirar un temporal comprueba quién lo
creó y que ya no esté en uso. FTP no impide que otro cliente cambie el destino entre la comprobación y el renombrado.

La carpeta base configurada o la de acceso de la cuenta es el punto de partida. Puede ser un enlace.
ShareOn no inspecciona las carpetas superiores ni permite borrar o renombrar la base. Si no puede
listar la base, muestra un error. Por debajo de ella, los enlaces y los nombres no admitidos aparecen
bloqueados. Elige directamente el archivo original con un nombre admitido.

Si una fila es ilegible, ShareOn avisa de que el listado está incompleto y muestra las entradas válidas.
Solo sincroniza los archivos identificados en ambos lados. No crea ni renombra hacia un destino cuya
ausencia no puede confirmar. Cuando solo hay nombres bloqueados, los demás archivos siguen disponibles.

Para borrar una carpeta se comprueban primero la carpeta y todo el árbol. Si no hay MLSD, se solicita `LIST -a`
para incluir las entradas ocultas. Si el servidor rechaza el listado o devuelve entradas ilegibles,
el borrado se bloquea. Puedes cancelar el borrado entre operaciones. Si lo cancelas o el árbol cambia
durante el borrado, revisa qué elementos quedan. Los cambios ya aplicados no se deshacen.

Si una referencia de sincronización anterior contiene tamaños distintos, conserva las dos copias
y compara el contenido. Para resolver el conflicto, deja archivos idénticos en ambos lados y vuelve
a sincronizar. Borrar y crear de nuevo una tarea de descarga elimina esa referencia y puede
sobrescribir cambios locales.

## Guardar en…

La descarga se completa en la app antes de abrir el documento elegido. El proveedor puede vaciar
el documento al abrirlo. Si informa del tamaño al cerrar, ShareOn lo compara con los bytes escritos.
Cuando el proveedor no informa del tamaño, pueden quedar restos si no ha truncado el documento.
Si la escritura falla o se retira la autorización, ShareOn intenta dejarlo
vacío y comprobarlo sin eliminarlo. No puede recuperar el contenido anterior. Si aparece el aviso
de documento incompleto, comprueba el destino antes de volver a guardar.

## Compilar

Instala el JDK 17 y la plataforma 36 del SDK de Android. Configura la ruta del SDK con `ANDROID_HOME` o mediante `sdk.dir` en `local.properties`. Desde la raíz del proyecto, ejecuta las mismas pruebas y el análisis estático que en [CI](.github/workflows/ci.yml).

```bash
./gradlew :core:test :app:testDebugUnitTest :app:lintDebug
```

Para comprobar un componente concreto o generar el paquete de distribución, usa las tareas correspondientes.

```bash
./gradlew :core:test --tests '*ConfigParserTest'   # parser
./gradlew :core:test --tests '*SigV4Test' --tests '*SyncEngineTest'   # firma S3 (vectores oficiales de AWS) y sincronización
./gradlew :core:test --tests '*MultiProtocolIntegrationTest'   # SFTP :2222, FTP :2121, FTPS :2990, WebDAV :8088/:8089, S3 :9000 (se saltan si no hay servidores)
./gradlew :app:testReleaseUnitTest                 # Robolectric (las pruebas SMB necesitan un Samba en 127.0.0.1:445)
./gradlew :app:lintRelease :app:bundleRelease      # AAB para Google Play
```

Salida: `app/build/outputs/bundle/release/app-release.aab` (y `assembleRelease` → APK).

### Clave de subida

`keystore/shareon-upload.jks` (alias `shareon`), contraseña en `keystore/keystore.properties` o en las variables
`SHAREON_STORE_PASSWORD` / `SHAREON_KEY_PASSWORD`. La carpeta `keystore/` está fuera de git: **haz copia de
seguridad** (gestor de contraseñas o similar). Con Play App Signing activado, Google guarda la clave de firma final y
esta es solo la clave de subida; si se pierde, se puede pedir a Google que la restablezca.

Para compilar, firmar y publicar en Google Play desde el Mac: [docs/play-release.md](docs/play-release.md).

## Cuentas en la nube: Dropbox, Google Drive, OneDrive y Box

Cada proveedor exige que la app esté registrada en su consola. Sin registro, ese proveedor no aparece en la app.
Copia [oauth.properties.example](oauth.properties.example) a `oauth.properties` en la raíz del proyecto y edita esa copia local.
Git ignora `oauth.properties`. También puedes configurar las claves con variables `SHAREON_*`.
Las claves se compilan en la app. Tras editarlas, ejecuta `./gradlew :app:installDebug` para instalar la app con la configuración actualizada.
Una empresa puede usar sus propias apps con la configuración gestionada
(`oauth_dropbox_app_key`, `oauth_onedrive_client_id`, `oauth_box_client_id`/`oauth_box_client_secret`).

URI de redirección para Dropbox, Microsoft y Box: **`http://localhost:53682/`** (la app escucha en ese puerto solo
durante el inicio de sesión; RFC 8252).

| Proveedor | Dónde se registra | Qué poner en `oauth.properties` |
| --- | --- | --- |
| Dropbox | dropbox.com/developers/apps → «Scoped access», «Full Dropbox»; permisos `files.metadata.read`, `files.content.read`, `files.content.write`, `account_info.read`; añadir la URI de redirección | `dropbox.appKey` (sin secreto: PKCE) |
| OneDrive | portal.azure.com → Microsoft Entra → Registros de aplicaciones → cuentas de cualquier organización y personales; plataforma «Aplicaciones móviles y de escritorio» con la URI de redirección; permisos delegados `Files.ReadWrite`, `offline_access`, `User.Read` | `onedrive.clientId` |
| Box | developer.box.com → Custom App → «User Authentication (OAuth 2.0)»; ámbito «Read and write all files and folders»; URI de redirección | `box.clientId`, `box.clientSecret` |
| Google Drive | console.cloud.google.com → API de Google Drive activada → Pantalla de consentimiento (ámbito `.../auth/drive`) → ID de cliente OAuth tipo **Android** con paquete `app.shareon` y la huella SHA-1 del certificado de firma de Play (Play Console → Integridad de la app) y la de la clave de subida | `google.enabled=true` |

Avisos:
- **Dropbox**: una app nueva está en modo desarrollo (máx. 500 usuarios); para más, pedid «Production» en la consola.
- **Google Drive**: el ámbito completo de Drive es *restringido*. Para publicarla a cualquiera hay que pasar la
  verificación de Google y una evaluación de seguridad (CASA) de un tercero, que es de pago. Hasta entonces solo
  funciona con hasta 100 usuarios de prueba añadidos en la consola.
- **Box**: el secreto viaja dentro de la app (Box no admite PKCE), igual que en el SDK oficial de Box.

## Estructura

| Componente | Responsabilidad |
| --- | --- |
| [core](core/src/main/kotlin/app/shareon/core) · Kotlin/JVM | [Interfaz de acceso remoto](core/src/main/kotlin/app/shareon/core/RemoteSession.kt), protocolos, [configuración](core/src/main/kotlin/app/shareon/core/ConfigParser.kt) y [motor de sincronización](core/src/main/kotlin/app/shareon/core/Sync.kt). |
| [app](app/src/main/java/app/shareon) · Android | Interfaz en Compose, [tareas de sincronización](app/src/main/java/app/shareon/sync/SyncJobs.kt), [almacenamiento mediante SAF](app/src/main/java/app/shareon/sync/SafTree.kt) y [auditoría](app/src/main/java/app/shareon/data/Auditor.kt). |
| [web](web/README.md) | Sitio en español e inglés y pruebas del Worker de Cloudflare. |

Para seguir el tratamiento de conflictos, consulta las [pruebas del motor](core/src/test/kotlin/app/shareon/core/SyncEngineTest.kt) y las [pruebas con el proveedor de documentos de Android](app/src/test/java/app/shareon/SyncSafTest.kt).

## Configuración gestionada

La gestión por MDM es opcional. Google Play lee el [esquema de restricciones](app/src/main/res/xml/app_restrictions.xml) y cualquier consola EMM
compatible con Android Enterprise muestra cada clave con su título y descripción.

| clave | tipo | por defecto |
| --- | --- | --- |
| `smb_display_name`, `smb_host`, `smb_share`, `smb_path`, `smb_domain`, `smb_username`, `smb_password` | string | — |
| `smb_port` | integer | 445 |
| `smb_encrypt` | bool | true |
| `smb_read_only` | bool | false |
| `connections_json` | string (JSON) | — |
| `lock_connections` | bool | true |
| `allow_user_connections`, `allow_upload`, `allow_create_folder`, `allow_rename`, `allow_delete`, `allow_export` | bool | true |
| `require_app_lock` | bool | false |
| `config_version`, `support_message` | string | — |
| `user_name`, `user_email`, `device_name`, `device_serial` | string | — (valores para `%USER_NAME%`, `%EMAIL%`, `%DEVICE_NAME%`, `%SERIAL%`) |
| `protocol` | choice | `smb` (conexión 1: `smb`, `sftp`, `ftps`, `ftp`, `webdavs`, `webdav`, `s3`) |
| `host_key` | string | — (conexión 1, SFTP: huella `SHA256:…` fijada; MD5 no se admite) |
| `ssh_private_key` | string | — (conexión 1, SFTP: clave privada OpenSSH/PEM; `smb_password` = su frase si está cifrada) |
| `oauth_dropbox_app_key`, `oauth_onedrive_client_id`, `oauth_box_client_id`, `oauth_box_client_secret` | string | — |
| `allowed_protocols` | multi-select | todos |
| `allow_insecure_connections` | bool | true (false = sin FTP, sin WebDAV HTTP, sin SMB sin cifrar) |
| `require_sftp_host_key` | bool | false (true = SFTP solo con huella explícita válida; TOFU recordado no basta) |
| `audit_endpoint` | string | — (vacío = sin auditoría; ver abajo) |
| `audit_format` | choice | `json` (`json`, `cef`, `splunk_hec`) |
| `audit_token` | string | — |
| `audit_include_paths` | bool | true (false = hash SHA-256 de `path` y `target`, `share` en claro) |

### Auditoría hacia el SIEM (`audit_*`)

Con `audit_endpoint` la app registra cada acción y la envía al SIEM; sin él no registra nada.

Con `audit_include_paths=false`, ShareOn envía como hash las rutas de la operación en `path` y `target` cuando están presentes. El campo `share` sigue incluyendo en claro el recurso compartido o la carpeta base configurada para la conexión. En SFTP, FTP, WebDAV y servicios de nube, esa carpeta puede ser una ruta. Por ejemplo, si la base es `/equipos/persona-017`, el colector puede leer ese valor aunque se oculten las rutas de la operación. Esta opción no anonimiza el evento.

La auditoría también incluye las conexiones propias del empleado, permitidas por defecto, y las conexiones de empresa que pueda modificar si se desactiva `lock_connections`. En ambos casos, la carpeta base se envía en claro y puede identificar a una persona. Si TI necesita controlar todas las carpetas base, desactive `allow_user_connections` y mantenga activado `lock_connections` antes de activar la auditoría.

- **Eventos** (`event_type`): `connect`, `login_failed`, `file_open`, `file_offline`, `export_share`, `export_open_with`,
  `export_save`, `file_upload`, `folder_create`, `file_rename`, `file_delete`, `folder_sync`, `config_applied`, cada
  uno con `outcome` = `success`, `failure` o `blocked` (bloqueado por política: lo que más interesa a DLP).
  Llevan usuario, email, dispositivo y número de serie (variables `user_name`, `user_email`, `device_name`,
  `device_serial`), conexión, protocolo, servidor, share, ruta, tamaño y error.
- **Destinos**: `https://…` (POST; `json` = lista de objetos, `cef` = una línea CEF por evento en text/plain,
  `splunk_hec` = sobres de Splunk HEC) o `tls://host:6514` (syslog RFC 5424 sobre TLS con marco RFC 5425, en CEF o
  JSON). HTTP y syslog sin cifrar se rechazan. Ejemplos: Splunk `https://splunk:8088/services/collector/event` +
  `splunk_hec`; QRadar/ArcSight o un reenviador AMA de Sentinel `tls://colector:6514` + `cef`; Logstash, Cribl,
  Fluent Bit o una Function delante de Sentinel/Elastic `https://…` + `json`.
- **Token**: un valor suelto va como `Authorization: Bearer …` (`Splunk …` con HEC); `Basic …`/`Splunk …` tal cual;
  `Cabecera: valor` usa esa cabecera (p. ej. `DD-API-KEY: …`). Se oculta en Diagnóstico como las contraseñas.
- **Entrega**: cola en disco (máx. 5000 eventos; si se llena se descartan los más antiguos y se cuentan), envío con
  WorkManager cuando hay red, reintentos con espera exponencial, lotes de 200 que se parten si el colector responde 413.
  En Android, una prueba local vincula cada evento con su destinatario e identidad al capturarlo. Con procedencia
  compatible se conservan la atribución, la hora y el orden. `config_applied` precede a la primera actividad de su
  configuración. Si la política de rutas se endurece, la cola y las escrituras pendientes adoptan el ajuste más
  restrictivo. Relajar la política conserva el hash que ya se aplicó a la ruta y al destino del archivo.

  Cambiar el destinatario, la identidad o el token, o desactivar válidamente la auditoría, descarta la actividad
  pendiente afectada, incluida la aún sin escribir. Volver a la configuración anterior no reactiva esos eventos.
  Las colas heredadas sin prueba de procedencia, incluso de 1.2.0 y con el mismo destinatario, se descartan y se cuentan.
  En un reinicio, un token sustituido tampoco puede verificar los eventos pendientes del anterior. Una lectura MDM
  fallida conserva la retención de la cola hasta que se pueda comprobar una política válida.

  Los descartes se contabilizan una vez por causa. El diario permite reanudar la transición tras un reinicio cuando
  alguna de sus copias se pudo guardar. Una solicitud que ya se inició puede terminar bajo su configuración original.
  Las filas descartadas no reaparecen al volver a 1.2.0. Esa versión ignora el diario y la cabecera de contadores, y al
  reescribir la cola pierde el historial de descartes. Un rollback tampoco conserva las garantías nuevas de verificación.
- **Estado en la consola MDM**. La app publica `config`, `config_warnings` y `audit_delivery`. Un fallo operativo
  activo o una pérdida operativa registrada, como un desbordamiento de la cola, mantienen `ERROR`. La recuperación
  de la cola conserva ese contador separado de los descartes de política o procedencia. Cuando solo quedan estos últimos,
  el estado es `INFO` y mantiene sus recuentos por causa. Si la cola no puede leerse, el EMM recibe un `ERROR` genérico
  con `queue_status=unavailable`. Diagnóstico muestra la cola, el último envío y un botón «Enviar ahora».

### Varias conexiones y protocolos (`connections_json`)

```json
[
  {"id": "azure", "name": "Azure Files", "host": "cuenta.file.core.windows.net", "share": "docs",
   "domain": "AZURE", "username": "cuenta"},
  {"id": "sftp", "name": "Servidor SSH", "protocol": "sftp", "host": "files.empresa.com",
   "username": "%USER_NAME%", "path": "/home/%USER_NAME%", "host_key": "SHA256:<huella del servidor>"},
  {"id": "nube", "name": "Nextcloud", "host": "https://nube.empresa.com/remote.php/dav/files/%USER_NAME%",
   "username": "%USER_NAME%"},
  {"id": "ftp", "name": "FTP proveedores", "protocol": "ftps", "host": "ftp.empresa.com", "share": "entrada", "read_only": true},
  {"id": "deploy", "name": "Servidor con clave", "protocol": "sftp", "host": "deploy.empresa.com", "username": "deploy",
   "private_key": "<ssh_private_key_omitted>"},
  {"id": "s3", "name": "Backups S3", "protocol": "s3", "host": "s3.eu-west-1.amazonaws.com", "share": "mi-bucket",
   "region": "eu-west-1", "username": "<your-access-key-id>", "password": "<your-secret-access-key>", "read_only": true}
]
```

- `protocol` se puede omitir si `host` es una URL (`smb://`, `sftp://`, `ftps://`, `ftp://`, `davs://`, `https://`, `http://`).
- `share`: en SMB es la carpeta compartida (obligatoria); en WebDAV la ruta base; en SFTP/FTP la carpeta raíz (vacío = carpeta de inicio);
  en S3 el bucket (vacío = la raíz muestra todos los buckets). En S3: `region` (o `domain`), usuario = access key id,
  contraseña = secret key, `encrypt: false` = HTTP (solo para un MinIO local).
- `private_key` (SFTP): la clave viaja en la configuración; quien administre el MDM puede verla. Mejor una clave dedicada
  y de solo lectura en el servidor.
- `host_key`: si se indica, cualquier otra clave SSH se rechaza antes de enviar la contraseña. Sin ella, la primera
  clave se recuerda y un cambio posterior se bloquea (posible ataque). Se obtiene con `ssh-keyscan host | ssh-keygen -lf -`.
  Solo se admite el formato `SHA256:…`; ver «Huellas MD5 retiradas».
- Si `allowed_protocols` o `allow_insecure_connections` impiden usar una conexión gestionada, la app la bloquea y una conexión local con el mismo identificador no la sustituye. Diagnóstico muestra el motivo para las conexiones visibles. Si ocultaste la conexión y `lock_connections` sigue en `false`, es posible que solo veas el número de avisos. Pulsa **Restaurar conexiones ocultas** en Diagnóstico para ver el detalle.
- Por defecto, ShareOn solo confía en las CA del sistema. Esto incluye AWS S3, conexiones personales,
  nube, intercambio de tokens OAuth y destinos de subida y descarga devueltos por los proveedores.
  Un NAS personal que dependa de una CA instalada a mano necesitará una cadena de confianza del sistema.
  Si la inspección TLS corporativa sustituye certificados de nube, prepare una ruta sin inspección antes de actualizar.
- WebDAVS, FTPS y S3 propio configurados por MDM también admiten las CA del perfil mientras se mantengan
  el identificador, protocolo, host y puerto originales. Cambiar el host o el puerto elimina la excepción.
  El colector SIEM gestionado admite las CA del perfil y no sigue redirecciones. Se conserva el lote ante un 307 o 308.
  Android no distingue el origen de instalación de esas CA. Antes del despliegue, IT debe impedir la instalación
  manual de certificados en el perfil y verificar su almacén.
- Nube y tokens requieren HTTPS. El callback local de OAuth usa HTTP en loopback. El colector solo admite HTTP
  en loopback para pruebas. El navegador y Play Services aplican sus propias reglas de confianza.

- Los booleanos se aceptan también como texto (`"true"`, `"false"`, `"1"`, `"sí"`).
- `smb_host` admite `smb://cuenta.file.core.windows.net/share1/docs`.
- `connections_json` admite una lista, `{"connections":[...]}` o el JSON de FE File Explorer.
- La contraseña enviada por MDM la pueden ver sus administradores. Si se deja vacía, la app la pide una vez y la guarda cifrada.
- Sin MDM la app funciona igual: el usuario añade sus conexiones desde la pantalla principal.

## Pantallas

Conexiones · Navegador (ordenar, buscar, favoritos, subir archivo/foto, nueva carpeta, renombrar, eliminar, marcar varios para descargar o borrar) ·
Vista previa de imagen, texto y PDF · Contraseña · Editor con "Probar conexión" · Diagnóstico paso a paso ·
Bloqueo con biometría o PIN · Archivos sin conexión.

## Límites conocidos

- FTPS: modo explícito (AUTH TLS); servidores que exigen reutilizar la sesión TLS en el canal de datos
  (vsftpd `require_ssl_reuse=YES`) pueden fallar.
- S3: firma V4 con direccionamiento por ruta (path-style); con un bucket de otra región la app
  avisa de que la región no coincide y muestra la correcta si el servidor la indica, pero no cambia sola: usa el endpoint
  y la región del bucket. Sin STS/credenciales temporales.
- Sincronización: copia archivos nuevos o cambiados; no propaga borrados y deja sin tocar los archivos cambiados en
  los dos lados (los avisa como conflicto). WorkManager programa la sincronización automática
  cada 6 horas. Solo se ejecuta si Android considera que la red no tiene límite de datos y la batería no está baja.
- Nube: Dropbox, Google Drive, OneDrive y Box probados contra simulaciones de sus API (paginación, subidas grandes,
  conflictos, renovación de tokens), no contra cuentas reales. Borrar los envía a la papelera del proveedor (Dropbox
  los conserva en su historial). Google Docs/Hojas/Presentaciones se ven como .docx/.xlsx/.pptx y se descargan exportados;
  no se pueden sobrescribir.
- No incluidas: bóvedas Cryptomator.

- Kerberos/AD DS no está soportado (solo NTLMv2).
- Muchas operadoras móviles bloquean el puerto 445; la app lo detecta y lo explica.
- No se admite una URL de configuración remota. ShareOn informa del estado mediante [Keyed App States](app/src/main/java/app/shareon/data/Auditor.kt) en dispositivos gestionados.


## Administración y políticas de acceso

### Control explícito de huellas SFTP

`require_sftp_host_key` es booleano y vale **false por defecto**. Omitirlo conserva la configuración anterior, incluido TOFU. Con **true**, una conexión SFTP necesita `host_key` configurada con una huella válida: SHA-256 OpenSSH de 32 bytes en Base64 (`SHA256:…`). Las huellas MD5 ya no se admiten (ver abajo). Un texto arbitrario, una huella malformada o una clave aprendida en el almacén TOFU no satisfacen esta política. La huella se debe obtener/verificar por un canal confiable del administrador; una forma válida no prueba por sí sola la identidad del servidor. Se conserva la comparación real de la clave del servidor al conectar.

Ejemplo de claves administradas, con el valor de huella reemplazado por la huella real validada antes del despliegue:

```json
{
  "protocol": "sftp",
  "smb_host": "files.example.invalid",
  "smb_port": 22,
  "smb_username": "usuario-de-proyecto",
  "host_key": "SHA256:<huella-verificada-del-servidor>",
  "require_sftp_host_key": true,
  "allow_insecure_connections": false
}
```

El marcador del ejemplo no es una huella válida y se rechazará. Diagnóstico muestra el motivo del bloqueo de cada conexión gestionada visible que incumple la política. La app impide también usar las conexiones personales incompatibles. La política se reevalúa al adquirir sesiones en caché y antes/después de sus operaciones, y durante callbacks de progreso de descarga/subida. La sincronización consulta también la política antes de abrir el árbol local y en los callbacks de progreso de ambas direcciones. Retirar un job impide publicar una descarga en curso o recrear su estado, y se rechazan los resultados tardíos del selector para conexiones retiradas. Una operación bloqueada no se reintenta como desconexión. Las comprobaciones son cooperativas: una llamada de red bloqueada puede esperar al timeout y no se pueden revertir bytes ya aceptados por un servidor.

#### Huellas MD5 retiradas

Una `host_key` en formato MD5 (`MD5:aa:bb:…` o `aa:bb:…` sin prefijo) ya no se acepta, con o sin `require_sftp_host_key`. La conexión falla en cerrado: no se ignora la huella ni se recurre a TOFU, la conexión administrada queda bloqueada (aunque `lock_connections` sea false, una edición local guardada no la sustituye), con un aviso en Diagnóstico (`config_warnings`), y la app no llega a conectar con el servidor. Para corregirlo, sustituye la huella por la SHA-256 **de la misma clave de host** que fijaba la huella MD5. Un servidor suele tener varias claves (Ed25519, ECDSA, RSA), y la app compara la huella con la clave que negocia, que es la Ed25519 si el servidor la ofrece. Una huella de otro tipo de clave se rechazará al conectar.

```sh
ssh-keyscan host > claves.txt
ssh-keygen -l -E md5 -f claves.txt      # localiza la línea cuyo MD5 coincide con la huella actual
ssh-keygen -l -E sha256 -f claves.txt   # copia la SHA256:… de esa misma línea (mismo tipo de clave)
```

Si no conservas la huella MD5 anterior o ninguna línea coincide, no copies la salida de `ssh-keyscan` sin más: confirma la huella SHA-256 (de la clave Ed25519 si existe) por un canal de confianza con quien administra el servidor, por ejemplo con `ssh-keygen -l -E sha256 -f /etc/ssh/ssh_host_ed25519_key.pub` en el propio servidor.

### Algoritmos de transporte

- SFTP usa el orden de intercambio de claves de sshj 0.40.0 (`curve25519-sha256` primero, después ECDH y grupos DH). Esta versión de sshj no ofrece intercambio híbrido post-cuántico (`mlkem768x25519-sha256`, `sntrup761x25519-sha512`); se preferirá cuando la librería lo incluya, manteniendo los clásicos como respaldo.
- HTTPS (WebDAV, S3, nubes) usa las versiones de TLS, cifrados y grupos por defecto de OkHttp y de la plataforma; la app no fuerza curvas ni grupos.
- WebDAV con HTTP Digest prefiere un reto SHA-256 compatible. Si se acaba usando MD5, la conexión sigue funcionando, pero «Probar conexión» lo muestra como aviso.

Con una clave privada seleccionada, el campo de contraseña sirve únicamente para descifrarla localmente. Si el servidor rechaza la clave pública, el error se devuelve: la frase **no** se reutiliza como contraseña remota. Para usar autenticación por contraseña de cuenta hay que configurar ese modo sin clave privada.

### Archivos de proyecto y recuperación SAF

Las descargas de sincronización usan un documento temporal hermano; un fallo de red, escritura o cancelación no abre/trunca la copia anterior. Tras completar y cerrar el temporal, el adaptador conserva el original con un nombre `.shareon-sync-backup-<UUID>` y promueve el nuevo documento. Comprueba el resultado de cada renombrado y utiliza la URI actualizada del proveedor.

Si no se admite renombrar, la operación falla conservando el original. Si falla la promoción, intenta restaurarlo. Si también falla la restauración, **no elimina el respaldo** y el informe señala el nombre de recuperación. Si falla borrar el respaldo después de guardar la copia nueva, conserva ambas y comunica el problema; no registra esa operación como sincronización correcta. Los nombres `.shareon-sync-…` quedan reservados y excluidos de posteriores sincronizaciones para impedir que temporales/respaldo se suban al servidor. No deben usarse para archivos de usuario.

Recuperación: detén nuevas sincronizaciones sobre esa carpeta, inspecciona las copias con el proveedor de archivos y restaura deliberadamente el respaldo indicado tras verificar su contenido. No borres respaldos sin comprobarlos. No se modifican documentos ajenos al destino de la sincronización durante estas operaciones.

SAF y `DocumentFile.renameTo` no ofrecen una transacción universal: el proveedor puede cambiar la URI o rechazar operaciones; un cierre de proceso durante el intercambio puede dejar documentos de recuperación. Se necesita espacio para el original y la copia nueva y deben validarse los proveedores reales usados por la organización. Los adaptadores `LocalTree` que no implementen `replace` rechazan escrituras en lugar de volver al truncado inseguro. Referencia: https://developer.android.com/reference/androidx/documentfile/provider/DocumentFile#renameTo(java.lang.String)

### Retirada y diagnóstico

`status: delete` se procesa a nivel de aplicación aunque no haya un ViewModel abierto. Comparte con el borrado manual la purga de contraseña, clave privada, tokens OAuth, tareas/estado de sincronización, configuración local de ese ID y archivos offline/previews propios de la app. No borra la carpeta SAF compartida ni archivos del usuario fuera de esas cachés. La conexión retirada deja de resolverse; las sesiones se revalidan y se cierran. La retirada invalida primero la generación de credenciales: los token stores de autorizaciones/refrescos antiguos y los prompts de contraseña anteriores no pueden volver a escribir ni borrar credenciales de un ID reprovisionado. Los editores también llevan esa generación y se comprueba que sigan siendo la pantalla propietaria activa, además de las restricciones vigentes, antes de guardar perfil o credenciales. Las escrituras se validan bajo el mismo bloqueo que la invalidación; las mutaciones de perfiles locales se serializan para evitar que dos retiradas resuciten una configuración. La limpieza de disco es asíncrona y muestra pendientes/errores en Diagnóstico; espera a que ambos contadores estén a cero antes de reutilizar un ID. Ante errores, vuelve a aplicar la retirada y verifica el almacenamiento; al iniciar se vuelve a procesar la configuración vigente.

La pantalla de Diagnóstico muestra políticas efectivas y motivos de bloqueo genéricos, estado de huella sin su valor, estado de credenciales sin su contenido, cola de auditoría y limpieza. Omite los valores recibidos, nombres/URLs/rutas de conexiones, usuarios, endpoint del colector y detalles técnicos de errores; no crea ni envía automáticamente un informe. Probar conexión y Enviar ahora siguen siendo acciones explícitas, y el bloqueo por política se comprueba antes de iniciar pruebas de red. La app ya relee restricciones al iniciar/reanudar y escucha `ACTION_APPLICATION_RESTRICTIONS_CHANGED`: https://developer.android.com/work/managed-configurations

### Validación y límites de despliegue

Los cambios se prueban localmente con Kotlin/JUnit y Robolectric, sesiones de memoria, documentos/archivos sintéticos y un proveedor de documentos de ensayo. Ese proveedor y su puente para una limitación de Robolectric viven únicamente en tests: no son una nueva integración SAF del producto. Antes del despliegue, comprueba los perfiles corporativos, la VPN y el proveedor SAF en un dispositivo real con la consola EMM que vaya a utilizar tu organización.

Revisa las [limitaciones de los canales de prueba de Managed Google Play](https://support.google.com/work/android/answer/6257696?hl=en) antes de validar la distribución de configuraciones gestionadas.

La invalidación protege el almacenamiento local frente a respuestas tardías; no revoca tokens en el proveedor cloud. Los diálogos de autenticación y operaciones de red ya iniciados dependen de cancelación cooperativa y de sus timeouts. Las pruebas de callbacks/tokens usan marcadores sintéticos y no certifican Android Keystore físico ni una autenticación Google/OAuth real. La autorización en un formulario nuevo sigue pasando por las políticas efectivas; un diagnóstico explícito de borrador no necesita que el perfil esté guardado.

## Sincronización y recuperación del estado anterior

El estado persistido usa un sobre de versión 1 con `context`, `revalidateUnknown` y `files`. El contexto es una huella SHA-256 de la configuración de destino y las raíces remota/local: ID, protocolo, host, puerto, share, ruta, dominio, usuario, cifrado, huella SSH y URI de la carpeta SAF. No incluye contraseñas, claves privadas ni tokens, ni guarda esos valores de configuración en claro dentro del contexto. Una etiqueta de conexión distinta no cambia su identidad. La huella identifica la configuración; no autentica por sí sola un servidor ni sustituye los controles de cada protocolo.

Un estado legado sin versión, malformado, de versión desconocida o de otro contexto **no se trata como un trabajo nuevo**. Antes de reemplazar un archivo que ya existe en ambos lados, comprueba el contenido mediante SHA-256 en streaming. Si coincide, adopta el baseline sin escribir el archivo. Si difiere, comunica conflicto y deja ambas copias sin tocar, también en los modos solo subida y solo descarga. Un error de lectura o cancelación no adopta el archivo.

La condición de revalidación se conserva al serializar y reiniciar. Cada entrada verificada se guarda por separado; haber verificado o copiado otros archivos no otorga confianza a los que siguen en conflicto o aún no se visitaron. El indicador se mantiene para archivos desconocidos futuros; no se elimina solo por haber finalizado una pasada. Las copias de archivos que solo existen en un lado siguen las reglas del modo seleccionado. Un conflicto requiere revisar y resolver el contenido; no se debe resetear el estado automáticamente para eludirlo.

Si un archivo ya existe en ambos lados y no hay una referencia verificada, ShareOn compara las copias incluso en una sincronización de un solo sentido. Si difieren, registra un conflicto y conserva ambas. Si la comparación falla, tampoco sobrescribe el archivo. Tras una copia correcta o adopción comprobada, las entradas confiables continúan detectando cambios mediante tamaños/fechas. No se promete detectar una modificación que conserve exactamente esos metadatos dentro del mismo contexto.

Los adaptadores `LocalTree` deben proporcionar una `stateIdentity` estable para reutilizar baselines persistidos; si falta o está vacía, los revalida. `SafTree` usa la URI del árbol concedido. Un cambio de URI/configuración puede provocar una revalidación adicional aunque los documentos sean los mismos. Se conservan la sustitución SAF con respaldo, las comprobaciones de políticas y la cancelación ya implementadas.

**Compatibilidad de vuelta atrás:** el código anterior no entiende este sobre y puede interpretar el estado como vacío, perdiendo la protección de conflictos al ejecutar una copia direccional. No se admite reutilizar estos estados con una versión anterior sin diseñar y probar antes una transición de retorno conservadora. Ni borrar estados ni bajar de versión es un procedimiento automático de recuperación.
