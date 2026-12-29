// Contenido en español (idioma principal). Todo sale del repositorio: README.md,
// CHANGELOG.md, SECURITY.md, whatsnew/ y, donde se indica, del código de la app.
// No añadir afirmaciones que no estén respaldadas ahí.
import { PACKAGE, PLAY_URL, VERSION, MIN_ANDROID, LAST_REVIEWED, ANALYTICS_ENABLED } from "../site.config.mjs";
import { table } from "./helpers.mjs";
import { controllerSpan } from "./controller.mjs";

// «Esta web» en Privacidad, según ANALYTICS_ENABLED (site.config.mjs).
const websiteAnalytics = ANALYTICS_ENABLED
  ? `<p>La app Android sigue sin SDK de analítica, publicidad ni informes de fallos; lo siguiente describe solo esta web, servida por Cloudflare Workers.</p>
<p>La analítica de visitas de DataBuddy (plan Free) está <strong>desactivada por defecto</strong>: no hay ninguna etiqueta de DataBuddy en el HTML y solo se carga tras pulsar «Aceptar» en el aviso de consentimiento. La base jurídica del tratamiento es tu <strong>consentimiento</strong> (art. 6.1.a RGPD); puedes retirarlo en cualquier momento con el botón permanente «Retirar consentimiento de analítica» presente en todas las páginas, salvo el formulario de ayuda y sus confirmaciones, donde no se carga ni muestra el aviso ni la analítica. Si Global Privacy Control (GPC) está activo en tu navegador, el script no se carga en ningún caso.</p>
<p>Para recordar tu decisión guardamos en <code>localStorage</code> la clave <code>shareon_analytics_consent</code> con el valor <code>accept</code> o <code>reject</code>; si aceptas, el script de DataBuddy guarda además un visitor ID aleatorio en <code>localStorage</code> (clave <code>did</code>) y un session ID en <code>sessionStorage</code> (clave <code>did_session</code>). Al rechazar o retirar el consentimiento, además de <code>shareon_analytics_consent</code>, quedan en el navegador las marcas <code>databuddy_opt_out="true"</code> y <code>databuddy_disabled="true"</code> para detener la medición también en otras pestañas, y se borran <code>did</code> y las claves <code>did_*</code> de <code>localStorage</code> y <code>sessionStorage</code>. En la ingesta se aplica un hash con una sal que rota cada día al identificador de visitante, no al de sesión. Sin aceptar, o con GPC, no se crea <code>did</code> ni se hacen peticiones a <code>cdn.databuddy.cc</code> ni <code>basket.databuddy.cc</code>.</p>
<p>Tras aceptar se carga desde <code>https://cdn.databuddy.cc/databuddy.2026-12-21.1.js</code> (versión fijada con integridad SRI) y envía eventos a <code>https://basket.databuddy.cc</code>: página, título, referente, idioma, zona horaria, tamaño de ventana, tiempo en página y desplazamiento, enlaces salientes (incluido el texto), Web Vitals y parámetros de atribución <code>utm_*</code>, que sí se envían como propiedades. Con <code>data-strip-params</code> se eliminan únicamente los ocho identificadores de clic publicitario <code>gclid</code>, <code>gbraid</code>, <code>wbraid</code>, <code>fbclid</code>, <code>msclkid</code>, <code>ttclid</code>, <code>twclid</code> y <code>li_fat_id</code>; con <code>data-track-interactions="false"</code> no se recogen clics de rabia ni muertos ni formularios abandonados. La dirección IP se usa para la entrega de las solicitudes, comprobaciones de seguridad y una ubicación aproximada (país, región y ciudad), y no se guarda en los registros normales de analítica.</p>
<p>DataBuddy actúa como encargado del tratamiento y conserva la mayoría de los datos indefinidamente mientras la cuenta esté activa; hay proveedores fuera de la UE, entre ellos Axiom en EE. UU. para registros de solicitudes y Cloudflare y Bunny.net con red global (detalle en la <a href="https://www.databuddy.cc/data-policy">política de datos de DataBuddy</a> y en su <a href="https://www.databuddy.cc/privacy">política de privacidad</a>). Al retirar el consentimiento con el botón permanente, el cargador invoca la exclusión de DataBuddy, borra el identificador local y deja de medir, pero envía a DataBuddy una última notificación de exclusión con el identificador y no suprime los datos ya recogidos en sus servidores. Para ejercer tus derechos o pedir la supresión de esos datos, usa el <a href="/ayuda">formulario de ayuda</a>.</p>
<p>Además, solo en la página del <a href="/ayuda">formulario de ayuda</a> se carga Cloudflare Turnstile para la protección contra el spam (ver abajo). No hay otros scripts de terceros ni fuentes de terceros.</p>`
  : `<p>Esta web no usa cookies propias, analítica ni fuentes de terceros. La sirve Cloudflare Workers. El único script de terceros es Cloudflare Turnstile, y solo en la página del <a href="/ayuda">formulario de ayuda</a> (ver abajo).</p>`;

export const ui = {
  lang: "es",
  locale: "es_ES",
  skip: "Saltar al contenido",
  navLabel: "Principal",
  langSwitch: "English",
  home: "Inicio",
  stepId: "paso",
  crumbsLabel: "Ruta de navegación",
  footerStatus: `Shareon ${VERSION} está en Producción de Google Play. Paquete <code>${PACKAGE}</code>.`,
  footerContact: `¿Una duda o un problema? Usa el <a href="/ayuda">formulario de ayuda</a>.`,
  footerReviewed: `Contenido revisado frente al repositorio el ${LAST_REVIEWED}.`,
  footerNav: "Pie de página",
  imgLogoAlt: "",
};

export const pages = [
  {
    id: "home",
    path: "/",
    updated: "2026-12-29",
    nav: "Inicio",
    title: "Shareon: archivos SMB 3, SFTP, FTPS, WebDAV y S3 en Android, gestionables por MDM",
    description:
      "Shareon es una app para Android que abre y sincroniza archivos por SMB 3, SFTP, FTPS, FTP, WebDAV y S3. IT la configura con Android Enterprise. En Google Play.",
    hero: true,
    h1: "Tus archivos de SMB 3, SFTP, FTPS, FTP, WebDAV y S3, en una sola app de Android",
    intro: `<p class="lead">Shareon es un cliente de archivos remotos para Android. Cada persona añade sus conexiones, o el equipo de IT las envía y las bloquea desde su MDM con la configuración gestionada de Android Enterprise.</p>
<p><span class="badge">En Google Play</span> La versión ${VERSION} está publicada en Producción de Google Play.</p>
<div class="cta-row"><a class="btn" href="${PLAY_URL}">Ver en Google Play</a><a class="btn btn-alt" href="/para-it">Para IT: configuración gestionada</a></div>`,
    body: `
<h2>Qué es Shareon</h2>
<p>Shareon (versión ${VERSION}, paquete <code>${PACKAGE}</code>) es una aplicación Android para abrir, gestionar y sincronizar archivos remotos mediante SMB 3, SFTP, FTPS, FTP, WebDAV y S3. Funciona en Android ${MIN_ANDROID} (API 26) o posterior, con interfaz en español e inglés, y está publicada en Producción de Google Play. La app conecta directamente el dispositivo con el servidor configurado (o con un proveedor externo, si tu organización lo configura por MDM), sin servidores propios intermedios y sin SDK de analítica, publicidad ni informes de fallos.</p>

<h2>Qué hace</h2>
<div class="grid">
  <div class="card"><h3>Seis protocolos</h3><p>SMB 3 (Azure Files, NAS, Windows) con cifrado por defecto, SFTP con contraseña o clave y huella SHA-256, FTPS explícito, FTP, WebDAV (Nextcloud, ownCloud, Synology…) y S3 (AWS, MinIO, Wasabi, Backblaze B2, Cloudflare R2). <a href="/protocolos">Detalles por protocolo</a>.</p></div>
  <div class="card"><h3>Explorar y trabajar</h3><p>Ordenar, buscar, filtrar por tipo, favoritos, subir archivos o fotos, crear carpetas, renombrar y eliminar. Desde la versión 1.4.0 incluye selección múltiple para descargar o borrar varios archivos de una vez, vista previa de imágenes, texto y PDF, y archivos sin conexión.</p></div>
  <div class="card"><h3>Sincronizar carpetas</h3><p>Copia archivos nuevos o modificados entre una carpeta del dispositivo y el servidor remoto. La sincronización periódica se programa cada 6 horas con WorkManager en redes sin límite de datos, normalmente Wi-Fi, no propaga borrados y marca como conflicto los archivos cambiados en ambos lados. <a href="/sincronizar-android-nas-smb">Guía para sincronizar con un NAS</a>.</p></div>
  <div class="card"><h3>Gestionable por IT</h3><p>El equipo de IT puede enviar conexiones, protocolos permitidos, huellas SSH fijadas, cifrado obligatorio, controles DLP y auditoría hacia su SIEM (JSON, CEF o Splunk HEC) mediante <a href="/para-it">configuración gestionada de Android Enterprise</a>.</p></div>
</div>

<h2>Datos clave</h2>
${table(
  ["Característica", "Detalle"],
  [
    ["Versión y disponibilidad", `Shareon ${VERSION} (paquete <code>${PACKAGE}</code>), publicada en Producción de Google Play. Descarga gratuita.`],
    ["Requisitos", `Android ${MIN_ANDROID} (API 26) o posterior. Interfaz en español e inglés.`],
    ["Protocolos publicados", "SMB 3, SFTP, FTPS (AUTH TLS), FTP, WebDAV (HTTPS/HTTP) y S3 compatible."],
    ["Sincronización", "Automática opcional, programada cada 6 horas en redes sin límite de datos (normalmente Wi-Fi); conserva ediciones locales en caso de conflicto y no propaga borrados."],
    ["Seguridad en el dispositivo", "Secretos cifrados con AES-256-GCM y Android Keystore, <code>allowBackup=false</code> y bloqueo biométrico o PIN opcional."],
    ["Administración IT", "39 claves opcionales en <code>app_restrictions.xml</code> (35 para protocolos y políticas MDM, 4 para proveedores externos), con estado en consola EMM y auditoría SIEM opcional."],
    ["Privacidad en la app", "Sin cuentas propias, sin servidores propios por los que pasen los archivos y sin SDK de analítica ni publicidad."],
  ],
  "Datos clave de Shareon",
)}

<figure class="figure">
  <picture>
    <source type="image/webp" srcset="{{img:social-preview-640.webp}} 640w, {{img:social-preview-1280.webp}} 1280w" sizes="(min-width: 1040px) 1000px, 100vw">
    <img src="{{img:social-preview-1280.webp}}" width="1280" height="640" loading="lazy" decoding="async" alt="Shareon: un cliente de archivos para Android con SMB 3, SFTP, FTPS, WebDAV y S3, gestionable desde tu MDM. Etiquetas: sincronización de carpetas, Azure Files, Android Enterprise.">
  </picture>
  <figcaption>Imagen de presentación del proyecto (en inglés).</figcaption>
</figure>

<h2>Pantallas</h2>
<p>Conexiones (con la carpeta destacada en cada tarjeta) · Navegador con menú ⋮ en archivos y carpetas y selección múltiple · Vista previa de imagen, texto y PDF · Contraseña · Editor de conexión con «Probar conexión» · Diagnóstico paso a paso (DNS, TCP, negociación, autenticación, carpeta compartida y listado) · Bloqueo con biometría o PIN · Archivos sin conexión.</p>
<p>La interfaz está en español e inglés. Requiere Android ${MIN_ANDROID} o posterior.</p>

<h2>Qué todavía no hace</h2>
<p>Shareon prioriza la transparencia sobre sus límites técnicos y de despliegue. La versión ${VERSION} está cubierta por pruebas automatizadas y flujos en emulador Android, aunque la entrega de configuración gestionada desde una consola EMM real (como Intune) todavía no se ha probado en producción. Además, existen estas limitaciones conocidas:</p>
<ul>
  <li>SMB solo con NTLMv2: no admite Kerberos ni AD DS.</li>
  <li>La sincronización no propaga borrados y no toca los archivos que cambian en los dos lados: los marca como conflicto.</li>
  <li>FTPS solo en modo explícito (AUTH TLS). Los servidores que exigen reutilizar la sesión TLS en el canal de datos pueden fallar.</li>
  <li>S3 con firma V4 y direccionamiento por ruta, sin credenciales temporales (STS).</li>
  <li>No abre bóvedas Cryptomator ni admite una URL de configuración remota.</li>
</ul>
<p>Muchas operadoras móviles bloquean el puerto 445 de SMB; la app lo detecta y lo explica.</p>

<h2>Preguntas frecuentes</h2>
{{faq}}

<h2>Instalar Shareon</h2>
<p>La versión ${VERSION} está disponible en la ficha pública de Google Play para Android ${MIN_ANDROID} o posterior. Para dudas o incidencias, consulta el <a href="/ayuda">formulario de ayuda</a>.</p>
<div class="cta-row"><a class="btn" href="${PLAY_URL}">Ver en Google Play</a></div>

<h2 id="ayuda">Ayuda</h2>
<p>¿Tienes una duda o un problema con la app? Escríbenos desde el <a href="/ayuda">formulario de ayuda</a>. Para informar de una vulnerabilidad, lee antes <a href="/seguridad#informar">Seguridad</a>.</p>
`,
    faq: [
      {
        q: "¿Está Shareon en Google Play?",
        a: `Sí. Shareon ${VERSION} (paquete ${PACKAGE}) está publicada en Producción de Google Play para dispositivos con Android ${MIN_ANDROID} (API 26) o posterior, con interfaz en español e inglés.`,
      },
      {
        q: "¿Necesito un MDM para usarla?",
        a: "No. Shareon funciona sin MDM en cualquier teléfono o tableta Android compatible: cada persona añade y gestiona sus propias conexiones SMB 3, SFTP, FTPS, FTP, WebDAV o S3 desde la pantalla principal. La configuración gestionada de Android Enterprise es opcional y solo se aplica si la app se despliega con una consola EMM.",
      },
      {
        q: "¿Mis archivos pasan por servidores de Shareon?",
        a: "No. Según el código publicado, Shareon no tiene cuentas propias ni servidores intermedios: los archivos viajan directamente entre el dispositivo Android y los servidores que configuras (SMB 3, SFTP, FTPS, FTP, WebDAV o S3). Si tu organización configura por MDM el acceso a un proveedor externo e inicias sesión en él, los archivos de esa conexión van a ese proveedor. La app solo envía registros al colector SIEM si tu organización activa audit_endpoint. La app Android no incluye SDK de analítica, publicidad ni informes de fallos.",
      },
      {
        q: "¿Qué versiones de Android admite?",
        a: `Shareon admite Android ${MIN_ANDROID} (API 26) o posterior. Las contraseñas y claves privadas se protegen con Android Keystore y AES-256-GCM, y la sincronización periódica requiere una red sin límite de datos, normalmente Wi-Fi.`,
      },
    ],
  },

  {
    id: "nas",
    path: "/sincronizar-android-nas-smb",
    updated: "2026-12-29",
    nav: "Guía NAS",
    title: "Cómo sincronizar una carpeta de Android con un NAS por SMB | Shareon",
    description:
      "Aprende a sincronizar una carpeta de Android con tu NAS por SMB en Shareon. Elige el sentido de la copia y resuelve problemas de conexión.",
    h1: "Cómo sincronizar una carpeta de Android con un NAS por SMB",
    // Textos de la app: SyncScreens.kt, EditorScreen.kt, ConnectionsScreen.kt, BrowserScreen.kt y
    // SmbErrors.kt en 1.4.0. Comportamiento: Sync.kt, SyncJobs.kt, SafTree.kt y SmbSession.kt.
    intro: `<p>Para sincronizar una carpeta de Android con un NAS por SMB, conecta el móvil por Wi-Fi a la red del NAS. En Shareon, añade una conexión SMB con la dirección del NAS y el nombre de la carpeta compartida. Abre la carpeta que quieras sincronizar y pulsa ⋮ → «Sincronizar esta carpeta». Elige el sentido de la copia y la carpeta del móvil. Puedes activar la sincronización automática, normalmente por Wi-Fi.</p>`,
    body: `
<nav class="toc" aria-label="En esta página"><ul>
  <li><a href="#requisitos">Qué necesitas</a></li>
  <li><a href="#pasos">Pasos</a></li>
  <li><a href="#sentido">Qué sentido elegir</a></li>
  <li><a href="#despues">Repetir, revisar o quitar la sincronización</a></li>
  <li><a href="#limites">Límites que conviene conocer</a></li>
  <li><a href="#no-conecta">Si no conecta</a></li>
</ul></nav>

<h2 id="requisitos">Qué necesitas</h2>
<ul>
  <li>Un móvil o tableta con Android ${MIN_ANDROID} o posterior y <a href="${PLAY_URL}">Shareon, gratis en Google Play</a>. Esta guía corresponde a la versión ${VERSION}.</li>
  <li>Un NAS con SMB activado y una carpeta compartida. Shareon usa SMB 3 con cifrado; si desactivas el cifrado, también admite SMB 2. No admite SMB 1.</li>
  <li>El usuario y la contraseña del NAS. Para copiar del móvil al NAS, ese usuario necesita permiso de escritura en la carpeta.</li>
  <li>El móvil y el NAS en la misma red.</li>
</ul>

<h2 id="pasos">Pasos</h2>
{{howto}}

<h2 id="sentido">Qué sentido elegir</h2>
${table(
  ["Opción en la app", "Qué hace", "Cuándo usarla"],
  [
    ["«Servidor → dispositivo»", "Copia al móvil lo nuevo o cambiado en el NAS.", "Llevar documentos o música del NAS en el móvil."],
    ["«Dispositivo → servidor»", "Copia al NAS lo nuevo o cambiado en el móvil.", "Guardar en el NAS las fotos del móvil."],
    ["«En ambos sentidos»", "Copia lo nuevo o cambiado de cada lado al otro.", "Trabajar con los mismos archivos en los dos sitios."],
  ],
  "Sentidos de sincronización",
)}
<p>La sincronización empareja la carpeta que tienes abierta en el NAS con la carpeta que eliges en el móvil, con sus subcarpetas: el contenido de una se copia directamente en la otra, según el sentido elegido. Si quieres separarlo de otros archivos, usa una carpeta propia en el lado que recibe la copia (en ambos sentidos, en los dos).</p>
<p>Si la conexión tiene activado «Solo lectura», solo aparece «Servidor → dispositivo».</p>

<h2 id="despues">Repetir, revisar o quitar la sincronización</h2>
<p>En la pantalla «Conexiones», abre el menú ⋮ de arriba y entra en «Sincronizaciones». Cada carpeta muestra la fecha y el resultado de la última vez. El primer botón, «Sincronizar ahora», la repite; el de la papelera quita la sincronización, pero no borra los archivos copiados.</p>

<h2 id="limites">Límites que conviene conocer</h2>
<ul>
  <li><strong>No es instantánea.</strong> Si activas la repetición, Shareon programa la sincronización cada 6 horas. Android puede retrasarla. Esa sincronización automática requiere una red sin límite de datos y que la batería no esté baja; «Sincronizar ahora» no. Si el NAS no está al alcance en ese momento, por ejemplo porque estás en otra Wi-Fi, esa vez falla y se prueba en la siguiente.</li>
  <li><strong>La sincronización no propaga los borrados.</strong> Un archivo borrado en un lado sigue en el otro. Con «En ambos sentidos» reaparece donde lo borraste; en un solo sentido, reaparece si lo borras en el destino.</li>
  <li><strong>No guarda versiones anteriores.</strong> Si cambias un archivo en el origen, la copia nueva sustituye a la anterior. No la uses como única copia de seguridad.</li>
  <li><strong>Los conflictos los resuelves tú.</strong> Si un archivo ha cambiado en los dos lados, Shareon no toca ninguno y lo indica en el resumen. Guarda ambas copias fuera de las carpetas sincronizadas antes de elegir qué versión conservar. Comprueba el sentido de la copia antes de volver a sincronizar. El conflicto seguirá apareciendo hasta que quites de su carpeta sincronizada la copia que descartes.</li>
  <li><strong>Una copia cortada puede quedar incompleta en el NAS.</strong> La siguiente vez puede aparecer como conflicto. Comprueba que el original del móvil está bien, borra la copia incompleta del NAS y sincroniza otra vez.</li>
  <li><strong>Algunos nombres se omiten sin aviso.</strong> No se copian archivos ni carpetas cuyo nombre contenga <code>\\ / : * ? " &lt; &gt; |</code>, ni los que empiecen o acaben con un espacio.</li>
</ul>

<h2 id="no-conecta">Si no conecta</h2>
<p>Pulsa «Probar conexión» en el editor de la conexión o en su menú ⋮. La prueba sigue este orden y se para en el primer fallo: DNS, TCP, negociación SMB, autenticación, carpeta compartida y listado de la carpeta. Busca abajo el mensaje que veas.</p>
${table(
  ["Mensaje de la app", "Qué comprobar"],
  [
    ["«No se ha encontrado ningún servidor»", "Solo afecta a la búsqueda automática: el NAS puede no anunciarse en la red. Comprueba que el móvil está en la misma Wi-Fi o escribe la IP del NAS en «Servidor»."],
    ["«No se encuentra el servidor»", "Revisa el nombre que has escrito. Si sigue fallando, usa la IP del NAS."],
    ["«No se puede conectar con ese puerto del servidor»", "Comprueba que el NAS está encendido, que tiene SMB activado y que su IP no ha cambiado. El puerto habitual es el 445. Con datos móviles es frecuente que la operadora lo bloquee: usa la Wi-Fi del NAS o una VPN."],
    ["«Usuario o contraseña incorrectos»", "Escribe el usuario del NAS, no el de otra cuenta. «Dominio» puede quedar vacío si tu NAS no usa ninguno. Shareon entra con NTLMv2, no con Kerberos."],
    ["«La carpeta compartida o la ruta base no existe»", "En «Carpeta compartida (share)» va el nombre del recurso compartido tal como aparece en el NAS. Las subcarpetas van en «Subcarpeta inicial (opcional)»."],
    ["«Sin permiso para esta carpeta o acción»", "Da permiso a ese usuario sobre la carpeta en el NAS; para subir archivos, también de escritura."],
    ["«El servidor no acepta cifrado SMB3»", "Activa el cifrado SMB 3 en el NAS si lo permite. Si no, y solo en una red de confianza, edita la conexión y desactiva «Exigir cifrado SMB3 (obligatorio en Azure Files)»: los archivos viajarán sin cifrar por esa red."],
  ],
  "Mensajes de error de la conexión y qué comprobar",
)}
<p>¿Sigue sin funcionar? Escríbenos desde el <a href="/ayuda">formulario de ayuda</a> con el paso que falla, sin contraseñas ni nombres de servidor. Más detalles técnicos en <a href="/protocolos#smb">SMB 3 en Shareon</a> y <a href="/seguridad#red">Seguridad en la red</a>.</p>
`,
    // Única fuente de los pasos visibles ({{howto}}) y del HowTo de JSON-LD.
    howto: [
      { name: "Conecta el móvil a la red del NAS", text: "Conecta el móvil por Wi-Fi a la red local del NAS." },
      { name: "Crea una conexión SMB", text: "Abre Shareon, pulsa «Añadir conexión» y comprueba que pone «Protocolo: SMB». Pulsa «Buscar servidores en mi red» y elige tu NAS. Si no aparece, escribe su nombre o su IP en «Servidor»." },
      { name: "Indica la carpeta y el usuario", text: "Escribe el nombre de la carpeta en «Carpeta compartida (share)» y rellena «Usuario» y «Contraseña» con los datos del NAS. Deja activado el cifrado SMB3." },
      { name: "Prueba y guarda", text: "Pulsa «Probar conexión». Cuando veas «Todo correcto.», pulsa «Guardar»." },
      { name: "Abre la carpeta del NAS", text: "Toca la conexión y entra en la carpeta que quieres sincronizar. Pulsa el menú ⋮ de arriba y elige «Sincronizar esta carpeta»." },
      { name: "Elige el sentido", text: "Marca «Servidor → dispositivo», «Dispositivo → servidor» o «En ambos sentidos». Para que se repita sola, marca también «Repetir cada 6 horas con WiFi»." },
      { name: "Elige la carpeta del móvil", text: "Pulsa «Elegir carpeta del dispositivo», selecciona la carpeta y da permiso. La primera copia empieza en ese momento: deja la app abierta hasta que aparezca «Sincronización terminada» y revisa el resumen." },
    ],
  },

  {
    id: "it",
    path: "/para-it",
    updated: "2026-12-29",
    nav: "Para IT",
    title: "Shareon para IT: configuración gestionada de Android Enterprise",
    description:
      "Claves de configuración gestionada de Shareon: conexiones, protocolos permitidos, huellas SSH, DLP, auditoría hacia el SIEM y estado en la consola MDM.",
    h1: "Shareon para IT: configuración gestionada",
    intro: `<p>Shareon admite la configuración gestionada de Android Enterprise. Desde un MDM compatible, el equipo de IT puede definir conexiones, limitar protocolos, restringir la subida, el borrado y la exportación de archivos y configurar el envío de eventos a su SIEM. La entrega desde una consola EMM real todavía no se ha probado.</p>
<p>El esquema está en la app, así que una consola EMM compatible muestra cada clave con su título y su descripción.</p>`,
    body: `
<div class="note" role="note">
  <p><strong>Configuración gestionada en la versión de Google Play.</strong> Shareon ${VERSION}, publicada en Producción, incluye el esquema de configuración gestionada y aplica los valores que Android le entrega desde el MDM.</p>
  <p>No se ha probado todavía un despliegue real en Intune ni en otro EMM, perfil de trabajo o dispositivo físico gestionado. Lo que sigue describe el comportamiento implementado y probado con pruebas automáticas.</p>
</div>

<nav class="toc" aria-label="En esta página"><ul>
  <li><a href="#claves">Resumen de claves</a></li>
  <li><a href="#conexiones">Varias conexiones (connections_json)</a></li>
  <li><a href="#politicas">Políticas y DLP</a></li>
  <li><a href="#auditoria">Auditoría hacia el SIEM</a></li>
  <li><a href="#estado">Estado en la consola MDM y diagnóstico</a></li>
  <li><a href="#retirada">Retirar una conexión</a></li>
  <li><a href="#faq">Preguntas frecuentes</a></li>
</ul></nav>

<h2 id="claves">Resumen de claves</h2>
<p>La app declara 39 claves en <code>app_restrictions.xml</code> (todas opcionales). Aquí se resumen las 35 aplicables a los protocolos publicados y la administración MDM.</p>
<p>Las otras 4 sirven para que la empresa configure sus propias apps OAuth de proveedores externos. Si las envías y la política permite esas conexiones, el usuario puede iniciar sesión en ese proveedor: la app guarda los tokens cifrados en el dispositivo y los archivos de esa conexión van al proveedor, no a un servidor tuyo. Esta integración solo se ha probado contra simulaciones, no con cuentas reales. Más en <a href="/privacidad">Privacidad</a>.</p>
${table(
  ["Grupo", "Claves", "Por defecto"],
  [
    ["Conexión 1", "<code>smb_display_name</code>, <code>protocol</code>, <code>smb_host</code>, <code>smb_share</code>, <code>smb_path</code>, <code>smb_domain</code>, <code>smb_username</code>, <code>smb_password</code>, <code>smb_port</code>", "<code>protocol</code> = <code>smb</code>; <code>smb_port</code> = 445"],
    ["Conexión 1: SMB", "<code>smb_encrypt</code>, <code>smb_read_only</code>", "true, false"],
    ["Conexión 1: SFTP", "<code>host_key</code> (huella <code>SHA256:…</code>), <code>ssh_private_key</code> (OpenSSH/PEM)", "—"],
    ["Varias conexiones", "<code>connections_json</code>", "—"],
    ["Bloqueo y operaciones", "<code>lock_connections</code>, <code>allow_user_connections</code>, <code>allow_upload</code>, <code>allow_create_folder</code>, <code>allow_rename</code>, <code>allow_delete</code>, <code>allow_export</code>, <code>require_app_lock</code>", "true (excepto <code>require_app_lock</code> = false)"],
    ["Protocolos y cifrado", "<code>allowed_protocols</code>, <code>allow_insecure_connections</code>, <code>require_sftp_host_key</code>", "todos, true, false"],
    ["Auditoría", "<code>audit_endpoint</code>, <code>audit_format</code>, <code>audit_token</code>, <code>audit_include_paths</code>", "vacío (sin auditoría), <code>json</code>, —, true"],
    ["Identidad (variables)", "<code>user_name</code>, <code>user_email</code>, <code>device_name</code>, <code>device_serial</code>", "Rellenan <code>%USER_NAME%</code>, <code>%EMAIL%</code>, <code>%DEVICE_NAME%</code>, <code>%SERIAL%</code>"],
    ["Otras", "<code>config_version</code>, <code>support_message</code>", "—"],
  ],
  "Claves de configuración gestionada por grupo",
)}
<ul>
  <li><code>protocol</code> admite <code>smb</code>, <code>sftp</code>, <code>ftps</code>, <code>ftp</code>, <code>webdavs</code>, <code>webdav</code> y <code>s3</code>.</li>
  <li><code>smb_host</code> admite una URL, por ejemplo <code>smb://cuenta.file.core.windows.net/share1/docs</code>.</li>
  <li>Los booleanos se aceptan también como texto (<code>"true"</code>, <code>"false"</code>, <code>"1"</code>, <code>"sí"</code>). Un valor no reconocido vuelve a su valor seguro por defecto y genera un aviso <code>config_warnings</code> que nombra la clave y el valor aplicado, nunca el recibido.</li>
  <li>La contraseña enviada por MDM la pueden ver sus administradores. Si se deja vacía, la app la pide una vez y la guarda cifrada en el dispositivo.</li>
</ul>

<h2 id="conexiones">Varias conexiones (<code>connections_json</code>)</h2>
<p>Una lista de conexiones en JSON. También acepta <code>{"connections":[...]}</code> y el JSON de FE File Explorer.</p>
<pre tabindex="0"><code>[
  {"id": "azure", "name": "Azure Files", "host": "cuenta.file.core.windows.net",
   "share": "docs", "domain": "AZURE", "username": "cuenta"},
  {"id": "sftp", "name": "Servidor SSH", "protocol": "sftp", "host": "files.empresa.com",
   "username": "%USER_NAME%", "path": "/home/%USER_NAME%",
   "host_key": "SHA256:&lt;huella del servidor&gt;"},
  {"id": "nube", "name": "Nextcloud",
   "host": "https://nube.empresa.com/remote.php/dav/files/%USER_NAME%",
   "username": "%USER_NAME%"},
  {"id": "s3", "name": "Backups S3", "protocol": "s3", "host": "s3.eu-west-1.amazonaws.com",
   "share": "mi-bucket", "region": "eu-west-1", "read_only": true}
]</code></pre>
<ul>
  <li><code>protocol</code> se puede omitir si <code>host</code> es una URL (<code>smb://</code>, <code>sftp://</code>, <code>ftps://</code>, <code>ftp://</code>, <code>davs://</code>, <code>https://</code>, <code>http://</code>).</li>
  <li><code>share</code> es la carpeta compartida en SMB (obligatoria), la ruta base en WebDAV, la carpeta raíz en SFTP y FTP, y el bucket en S3.</li>
  <li>Una <code>private_key</code> viaja en la configuración y la pueden ver los administradores del MDM. Mejor una clave dedicada y de solo lectura en el servidor.</li>
</ul>

<h2 id="politicas">Políticas y DLP</h2>
<ul>
  <li><strong>Protocolos permitidos.</strong> Las conexiones con un protocolo que no permiten <code>allowed_protocols</code> o <code>allow_insecure_connections</code> se quedan en la lista, bloqueadas y con el motivo, y el usuario no puede crearlas. <code>allow_insecure_connections</code> = false quita FTP, WebDAV por HTTP y SMB sin cifrar.</li>
  <li><strong>Huellas SFTP.</strong> Con <code>require_sftp_host_key</code> = true, una conexión SFTP necesita una <code>host_key</code> válida en formato <code>SHA256:…</code>; una clave recordada por primera conexión (TOFU) no basta. Las huellas MD5 ya no se aceptan. <a href="/seguridad#sftp">Cómo migrar</a>.</li>
  <li><strong>Operaciones.</strong> <code>allow_upload</code>, <code>allow_create_folder</code>, <code>allow_rename</code>, <code>allow_delete</code> y <code>allow_export</code> limitan lo que el usuario puede hacer con los archivos.</li>
  <li><strong>Conexiones propias.</strong> <code>allow_user_connections</code> decide si el usuario puede añadir las suyas y <code>lock_connections</code> si puede editar las gestionadas.</li>
  <li><strong>Bloqueo de la app.</strong> <code>require_app_lock</code> exige desbloquear con biometría o PIN.</li>
</ul>
<p>La política se vuelve a comprobar al reutilizar sesiones, antes y después de cada operación y durante el progreso de descargas, subidas y sincronizaciones. Las comprobaciones son cooperativas: una llamada de red ya en curso puede esperar a su tiempo límite, y no se pueden deshacer los bytes que el servidor ya aceptó.</p>
<p>En FTPS (comprobado), cada conexión TLS nueva comprueba la CA actual del perfil y se rechaza si se ha retirado; una conexión de datos ya abierta puede terminar, pero el archivo no se publica con su nombre final. En WebDAVS y S3, una transferencia ya iniciada puede terminar. Para cortar de inmediato una sesión abierta, retire o modifique también la conexión en el MDM.</p>
<p><strong>Certificados en el perfil.</strong> Las CA instaladas por el usuario o el MDM solo se admiten en conexiones gestionadas que conservan el protocolo, el servidor y el puerto originales, y nunca en AWS S3; el colector de auditoría que configura IT también las admite. Para que la confianza no dependa de certificados que cada persona añade por su cuenta, impida la instalación manual de certificados en el perfil, distribuya las CA solo con la política de certificados de su consola EMM y revise el almacén de certificados del perfil antes del despliegue. Android no indica a ShareOn quién instaló cada CA.</p>

<h2 id="auditoria">Auditoría hacia el SIEM</h2>
<p>Con <code>audit_endpoint</code> la app registra cada acción y la envía a tu SIEM. Sin esa clave no registra nada.</p>
<p>Con <code>audit_include_paths=false</code>, ShareOn envía como hash las rutas de la operación en <code>path</code> y <code>target</code> cuando están presentes. El campo <code>share</code> sigue incluyendo en claro el recurso compartido o la carpeta base configurada para la conexión. En SFTP, FTP, WebDAV y proveedores externos, esa carpeta puede ser una ruta. Por ejemplo, si la base es <code>/equipos/persona-017</code>, el colector puede leer ese valor aunque se oculten las rutas de la operación. Esta opción no anonimiza el evento.</p>
<p>La auditoría también incluye las conexiones propias del empleado, permitidas por defecto, y las conexiones de empresa que pueda modificar si se desactiva <code>lock_connections</code>. En ambos casos, la carpeta base se envía en claro y puede identificar a una persona. Si TI necesita controlar todas las carpetas base, desactive <code>allow_user_connections</code> y mantenga activado <code>lock_connections</code> antes de activar la auditoría.</p>
<p>Antes de activar la auditoría, revise las carpetas base. Use nombres neutros y evite nombres de personas, cuentas, identificadores individuales y datos sensibles. Si la base puede identificar a alguien y no debe llegar al colector, mantenga desactivada la auditoría de ShareOn hasta configurar una base adecuada. Si ya hubo envíos, revise con el responsable del colector los registros recibidos, su acceso y conservación.</p>
${table(
  ["Aspecto", "Detalle"],
  [
    ["Eventos", "<code>connect</code>, <code>login_failed</code>, <code>file_open</code>, <code>file_offline</code>, <code>export_share</code>, <code>export_open_with</code>, <code>export_save</code>, <code>file_upload</code>, <code>folder_create</code>, <code>file_rename</code>, <code>file_delete</code>, <code>folder_sync</code>, <code>config_applied</code>. Cada uno con <code>outcome</code> = <code>success</code>, <code>failure</code> o <code>blocked</code> (bloqueado por política)."],
    ["Contenido", "Usuario, correo, dispositivo y número de serie (de las variables de identidad), conexión, protocolo, servidor, carpeta, ruta, tamaño y error."],
    ["Destinos", "<code>https://…</code> por POST (<code>json</code>, <code>cef</code> o <code>splunk_hec</code>) o <code>tls://host:6514</code> (syslog RFC 5424 sobre TLS, en CEF o JSON). HTTP y syslog sin cifrar se rechazan."],
    ["Token", "Un valor suelto va como <code>Authorization: Bearer …</code> (<code>Splunk …</code> con HEC). También admite <code>Cabecera: valor</code>. Diagnóstico lo oculta."],
    ["Entrega", "Cola en disco de hasta 5000 eventos (si se llena, se descartan los más antiguos y se cuentan), envío con WorkManager cuando hay red, reintentos con espera exponencial y lotes de 200."],
  ],
  "Auditoría hacia el SIEM",
)}
<p>Ejemplos: Splunk con <code>https://splunk:8088/services/collector/event</code> y <code>splunk_hec</code>; QRadar, ArcSight o un reenviador AMA de Sentinel con <code>tls://colector:6514</code> y <code>cef</code>; Logstash, Cribl o Fluent Bit con <code>https://…</code> y <code>json</code>.</p>

<h2 id="estado">Estado en la consola MDM y diagnóstico</h2>
<p>La app publica su estado a la consola EMM (keyed app states) en <code>config</code>, <code>config_warnings</code> y <code>audit_delivery</code>. Un fallo de entrega activo o una pérdida registrada, como el desbordamiento de la cola, se publica como <code>ERROR</code>.</p>
<p>La pantalla Diagnóstico muestra las políticas efectivas y el motivo de cada bloqueo, el estado de la huella y de las credenciales sin su valor, la cola de auditoría con el último envío y un botón «Enviar ahora». No muestra nombres de conexión, URL, rutas, usuarios ni el endpoint del colector, y no envía ningún informe por su cuenta.</p>
<p>La app relee la configuración al iniciar y al volver a primer plano, y escucha <code>ACTION_APPLICATION_RESTRICTIONS_CHANGED</code>. Si falla una lectura de la configuración, conserva la última política aplicada.</p>

<h2 id="retirada">Retirar una conexión</h2>
<p>Envía la conexión con <code>status: delete</code>. La app borra su contraseña, clave privada, tokens OAuth, tareas y estado de sincronización, configuración local y archivos sin conexión. No borra la carpeta compartida del dispositivo ni archivos del usuario fuera de sus cachés. Diagnóstico muestra la limpieza pendiente; espera a que llegue a cero antes de reutilizar el mismo ID.</p>

<h2 id="faq">Preguntas frecuentes</h2>
{{faq}}
`,
    faq: [
      {
        q: "¿Funciona con mi MDM?",
        a: "Shareon declara su esquema de configuración gestionada como cualquier app de Android Enterprise, así que una consola EMM compatible muestra sus claves. No se ha probado todavía en un despliegue real de Intune ni de otro EMM: haz primero una prueba con pocos dispositivos.",
      },
      {
        q: "¿La versión de Google Play admite configuración gestionada?",
        a: `Sí. Shareon ${VERSION} incluye el esquema y lee la configuración gestionada de Android Enterprise. La entrega desde una consola EMM real no se ha probado todavía.`,
      },
      {
        q: "¿Qué pasa con una conexión que incumple la política?",
        a: "Se queda en la lista, bloqueada y con el motivo, y aparece un aviso en Diagnóstico. Una edición local guardada con el mismo ID no la sustituye.",
      },
      {
        q: "¿Necesito auditoría para usar la app?",
        a: "No. Sin audit_endpoint la app no registra ni envía ningún evento.",
      },
    ],
  },

  {
    id: "security",
    path: "/seguridad",
    updated: "2026-12-18",
    nav: "Seguridad",
    title: "Seguridad de Shareon: cifrado, huellas SSH, DLP y cómo informar de un fallo",
    description:
      "Cómo protege Shareon credenciales y conexiones: Android Keystore, SMB 3 cifrado, huellas SFTP SHA-256, controles DLP y cómo informar de una vulnerabilidad.",
    h1: "Seguridad",
    intro: `<p>Qué protege Shareon en el dispositivo y en la red, qué controles tiene IT y cómo informar de una vulnerabilidad.</p>`,
    body: `
<nav class="toc" aria-label="En esta página"><ul>
  <li><a href="#informar">Informar de una vulnerabilidad</a></li>
  <li><a href="#dispositivo">En el dispositivo</a></li>
  <li><a href="#red">En la red</a></li>
  <li><a href="#sftp">Huellas SFTP</a></li>
  <li><a href="#dlp">Controles para IT (DLP)</a></li>
  <li><a href="#desarrollo">En el desarrollo</a></li>
</ul></nav>

<h2 id="informar">Informar de una vulnerabilidad</h2>
<p>No publiques los detalles en abierto. Escríbenos desde el <a href="/ayuda">formulario de ayuda</a> (tema «Otra consulta», con el mensaje empezando por «Seguridad») e incluye la versión de la app, la versión de Android, el protocolo y el software de servidor implicados (sin nombres de host ni credenciales reales) y los pasos para reproducirlo. Respondemos lo antes posible. Solo la última versión recibe correcciones.</p>
<p>También en <a href="/.well-known/security.txt">/.well-known/security.txt</a>.</p>

<h2 id="dispositivo">En el dispositivo</h2>
<ul>
  <li>Contraseñas, claves privadas y tokens se guardan cifrados con AES-256-GCM y una clave del Android Keystore.</li>
  <li>La app no permite copia de seguridad (<code>allowBackup</code> = false) y excluye sus datos de la copia en la nube y de la transferencia entre dispositivos.</li>
  <li>El bloqueo opcional usa la biometría o el PIN del sistema; IT puede hacerlo obligatorio con <code>require_app_lock</code>.</li>
  <li>Las copias sin conexión y las vistas previas se guardan en el espacio privado de la app.</li>
</ul>

<h2 id="red">En la red</h2>
<ul>
  <li><strong>SMB 3</strong> cifra los datos por defecto (<code>smb_encrypt</code> = true).</li>
  <li id="ca"><strong>FTPS, WebDAV por HTTPS y S3 por HTTPS</strong> validan el certificado con las CA del sistema. Las CA instaladas por el usuario o el MDM solo se admiten en las conexiones gestionadas que conservan el protocolo, el servidor y el puerto originales, y nunca en AWS S3. El colector de auditoría que configura IT también las admite.</li>
  <li><strong>Conexiones personales con CA propia.</strong> Si el certificado del servidor depende de una CA que no es del sistema, la app rechaza la conexión, aunque esa CA esté instalada en el dispositivo. Para conectar, el servidor necesita un certificado emitido por una CA del sistema.</li>
  <li><strong>WebDAV con HTTP Digest</strong> prefiere un reto SHA-256 compatible. Si se acaba usando MD5, la conexión funciona, pero «Probar conexión» lo avisa.</li>
  <li><strong>SFTP</strong> usa sshj 0.40, que verifica las firmas Ed25519 con BouncyCastle en lugar de la biblioteca <code>net.i2p.crypto:eddsa</code>, sin mantenimiento (CVE-2020-36843). El intercambio de claves empieza por <code>curve25519-sha256</code>; esta versión de sshj todavía no ofrece intercambio híbrido poscuántico.</li>
  <li><strong>FTP y WebDAV por HTTP</strong> no cifran. La app avisa al elegirlos e IT puede prohibirlos con <code>allow_insecure_connections</code> = false.</li>
  <li>Con una clave privada SFTP, la frase solo sirve para descifrarla en el dispositivo; nunca se reutiliza como contraseña remota.</li>
</ul>

<h2 id="sftp">Huellas SFTP</h2>
<p>Con <code>host_key</code>, cualquier otra clave del servidor se rechaza antes de enviar la contraseña. Sin ella, la primera clave se recuerda y un cambio posterior se bloquea. Con <code>require_sftp_host_key</code> = true, solo vale una huella explícita y válida.</p>
<p>Solo se admite el formato OpenSSH <code>SHA256:…</code>. Una huella MD5 (<code>MD5:aa:bb:…</code> o <code>aa:bb:…</code>) es un error de configuración: la conexión gestionada queda bloqueada y la app no conecta. Para migrar, usa la huella SHA-256 de la <em>misma</em> clave de host:</p>
<pre tabindex="0"><code>ssh-keyscan host &gt; claves.txt
ssh-keygen -l -E md5 -f claves.txt      # localiza la línea cuyo MD5 coincide
ssh-keygen -l -E sha256 -f claves.txt   # copia el SHA256:… de esa misma línea</code></pre>
<p>La app compara la huella con la clave que negocia, que es la Ed25519 si el servidor la ofrece. Si no conservas la huella anterior, confirma la SHA-256 por un canal de confianza con quien administra el servidor.</p>

<h2 id="dlp">Controles para IT (DLP)</h2>
<ul>
  <li>Permitir o no subir, crear carpetas, renombrar, eliminar y exportar (compartir, abrir con otra app, guardar en el dispositivo).</li>
  <li>Protocolos permitidos y prohibición de conexiones sin cifrar.</li>
  <li>Conexiones bloqueadas para el usuario y prohibición de añadir las suyas.</li>
  <li>Auditoría al SIEM con el resultado <code>blocked</code> cuando una política impide una acción, y rutas como hash si se prefiere.</li>
</ul>
<p>Detalle de cada clave en <a href="/para-it">Para IT</a>.</p>

<h2 id="desarrollo">En el desarrollo</h2>
<ul>
  <li>Ninguna clave de firma, contraseña ni valor de cliente OAuth se guarda en el repositorio.</li>
  <li>Cada pull request pasa un análisis de secretos, análisis estático (SAST) y revisión de dependencias.</li>
</ul>
<p class="muted">Las pruebas se hacen con Kotlin/JUnit y Robolectric y con servidores de prueba locales. No certifican conformidad legal ni sustituyen una auditoría externa.</p>
`,
  },

  {
    id: "protocols",
    path: "/protocolos",
    updated: "2026-12-29",
    nav: "Protocolos",
    title: "Protocolos de Shareon: SMB 3, SFTP, FTPS, FTP, WebDAV y S3",
    description:
      "Qué admite Shareon en cada protocolo: SMB 3 con cifrado, SFTP con clave y huella, FTPS explícito, FTP, WebDAV con Basic y Digest, y S3 compatible.",
    h1: "Protocolos",
    intro: `<p>Shareon se conecta por SMB 3, SFTP, FTPS, FTP, WebDAV y S3. SFTP y FTPS siempre cifran la conexión; SMB y S3 lo hacen por defecto, WebDAV solo por HTTPS y FTP nunca. Para un NAS o un PC con Windows de tu red, lo habitual es SMB.</p>
<p>Qué admite Shareon en cada protocolo, con qué biblioteca y con qué límites conocidos.</p>`,
    body: `
${table(
  ["Protocolo", "Cifrado", "Para qué", "Valor de <code>protocol</code>"],
  [
    ['<a href="#smb">SMB 3</a>', "Sí, por defecto", "Azure Files, NAS, Windows", "<code>smb</code>"],
    ['<a href="#sftp">SFTP</a>', "Sí (SSH)", "Servidores Linux y SSH", "<code>sftp</code>"],
    ['<a href="#ftps">FTPS</a>', "Sí (TLS explícito)", "Servidores FTP con TLS", "<code>ftps</code>"],
    ['<a href="#ftp">FTP</a>', "No", "Servidores antiguos", "<code>ftp</code>"],
    ['<a href="#webdav">WebDAV</a>', "Con HTTPS", "Nextcloud, ownCloud, Synology", "<code>webdavs</code> / <code>webdav</code>"],
    ['<a href="#s3">S3</a>', "Con HTTPS", "AWS, MinIO, Wasabi, Backblaze B2, Cloudflare R2", "<code>s3</code>"],
  ],
  "Resumen de protocolos",
)}

<h2 id="smb">SMB 3</h2>
<ul>
  <li>Biblioteca smbj 0.15. Dialectos SMB 3.1.1, 3.0.2 y 3.0, con cifrado de datos. Si se desactiva el cifrado en la conexión, también SMB 2.1 y 2.0.2.</li>
  <li>Autenticación NTLMv2. Kerberos y AD DS no están soportados.</li>
  <li>Puerto 445 por defecto. Muchas operadoras móviles lo bloquean; la app lo detecta y lo explica.</li>
  <li>Diagnóstico paso a paso: DNS, TCP, negociación, autenticación, carpeta compartida y listado.</li>
  <li>Guía: <a href="/sincronizar-android-nas-smb">sincronizar una carpeta de Android con un NAS</a>.</li>
</ul>

<h2 id="sftp">SFTP</h2>
<ul>
  <li>Biblioteca sshj 0.40. Autenticación con contraseña o con clave privada OpenSSH o PEM.</li>
  <li>Huella del servidor fijada en formato <code>SHA256:…</code>, o recordada en la primera conexión. <a href="/seguridad#sftp">Más sobre huellas</a>.</li>
  <li>Intercambio de claves con <code>curve25519-sha256</code> primero.</li>
</ul>

<h2 id="ftps">FTPS</h2>
<ul>
  <li>Biblioteca Apache Commons Net 3.11. Modo explícito (AUTH TLS).</li>
  <li>Valida el certificado con las CA del sistema. Las instaladas por el usuario o el MDM solo valen en conexiones gestionadas sin cambios de protocolo, servidor ni puerto; una conexión personal con CA propia se rechaza. <a href="/seguridad#ca">Más sobre certificados</a>.</li>
  <li>Límite conocido: los servidores que exigen reutilizar la sesión TLS en el canal de datos (vsftpd <code>require_ssl_reuse=YES</code>) pueden fallar.</li>
</ul>

<h2 id="ftp">FTP</h2>
<ul>
  <li>Sin cifrado: la app avisa al elegirlo.</li>
  <li>IT puede prohibirlo con <code>allow_insecure_connections</code> = false o dejándolo fuera de <code>allowed_protocols</code>.</li>
</ul>

<h2 id="webdav">WebDAV</h2>
<ul>
  <li>Cliente HTTP OkHttp 4.12. Por HTTPS o por HTTP (este último, sin cifrar).</li>
  <li>Por HTTPS, las CA propias tienen el mismo límite que en FTPS. <a href="/seguridad#ca">Más sobre certificados</a>.</li>
  <li>Autenticación Basic y Digest; con Digest prefiere SHA-256 y avisa si se usa MD5.</li>
  <li>Para servidores como Nextcloud, ownCloud o Synology. Para Nextcloud, la dirección es <code>https://servidor/remote.php/dav/files/usuario</code>.</li>
</ul>

<h2 id="s3">S3</h2>
<ul>
  <li>Firma V4 (probada con los vectores oficiales de AWS) y direccionamiento por ruta (path-style).</li>
  <li>Usuario = access key id, contraseña = secret key, <code>share</code> = bucket (vacío para ver todos), <code>region</code> según el endpoint.</li>
  <li>Si la región de la conexión no es la del bucket, la app lo indica y muestra la correcta cuando el servidor la facilita. Edita la conexión con el servidor y la región que corresponden.</li>
  <li>Por HTTPS, las CA propias tienen el mismo límite que en FTPS y no se admiten en AWS S3. <a href="/seguridad#ca">Más sobre certificados</a>.</li>
  <li>Sin credenciales temporales (STS). <code>encrypt: false</code> usa HTTP y solo tiene sentido con un MinIO local.</li>
</ul>
`,
  },

  {
    id: "changelog",
    path: "/cambios",
    updated: "2026-12-29",
    nav: "Cambios",
    title: "Cambios en Shareon: novedades de cada versión",
    description:
      "Qué cambia para usuarios y administradores de IT en cada versión de Shareon, a partir del CHANGELOG del proyecto.",
    h1: "Cambios",
    intro: `<p>Qué cambia para usuarios y administradores de IT en cada versión. Resumen del CHANGELOG del proyecto.</p>`,
    body: `
<h2 id="v1-4-0">1.4.0</h2>
<p class="muted">Versión en Producción de Google Play.</p>
<h3>Novedades</h3>
<ul>
  <li>Selección múltiple para descargar o eliminar varios archivos de una vez: pulsación larga en una fila para marcarla y toque en las demás. Al descargar se pide una única carpeta del teléfono y nunca se sobrescribe un archivo; al eliminar se pide una sola confirmación con el número de archivos y carpetas. Si algo falla o se cancela, un resumen explica qué ha ocurrido. IT: <code>allow_export</code>, <code>allow_delete</code> y las conexiones de solo lectura se aplican a cada archivo, y cada uno genera su evento de auditoría.</li>
</ul>
<h3>Cambios</h3>
<ul>
  <li>Lista de conexiones renovada: cada conexión destaca su carpeta.</li>
  <li>El menú ⋮ está ahora también en las carpetas y sustituye a la pulsación larga para abrir las acciones de un único archivo o carpeta.</li>
</ul>
<h3>Correcciones</h3>
<ul>
  <li>En horizontal con navegación de tres botones, la barra del sistema ya no tapa el menú de cada archivo ni el botón de añadir dentro de una carpeta.</li>
  <li>S3: cuando la región de una conexión no es la correcta, ShareOn lo indica y muestra la región correcta si el servidor la facilita, en lugar de informar de carpeta inexistente o contraseña incorrecta. «Probar conexión» y Diagnóstico muestran el mismo mensaje, y la app nunca cambia la región por su cuenta.</li>
</ul>

<h2 id="v1-3-1">1.3.1</h2>
<p class="muted">Versión anterior.</p>
<h3>Correcciones</h3>
<ul>
  <li>Al abrir una carpeta o volver atrás, ShareOn muestra la lista de esa carpeta. En 1.3.0 podía quedarse en pantalla la lista anterior mientras los toques actuaban sobre la nueva.</li>
</ul>

<h2 id="v1-3-0">1.3.0</h2>
<p class="muted">Versión anterior.</p>
<h3>Novedades</h3>
<ul>
  <li>Abrir el documento recién guardado desde la confirmación de descarga, cuando la exportación está permitida.</li>
  <li>Filtrar una carpeta por tipo de archivo desde el menú Ordenar.</li>
</ul>
<h3>Correcciones</h3>
<ul>
  <li>La sincronización conserva una edición local cuando la copia remota también ha cambiado o no hay una base común verificada, y la marca como conflicto.</li>
  <li>Las transferencias por FTP y FTPS avisan de un resultado incompleto en lugar de mostrar que han terminado bien.</li>
  <li>IT: una conexión gestionada rechazada por la política (<code>allowed_protocols</code>, <code>require_sftp_host_key</code> sin huella válida o <code>allow_insecure_connections</code> = false con un protocolo sin cifrar) se queda en la lista, bloqueada y con el motivo. Una edición local guardada con el mismo ID ya no ocupa su lugar y sus sincronizaciones se detienen con ese motivo.</li>
  <li>IT: un fallo temporal al leer la configuración gestionada conserva la última política y la configuración del SIEM aplicadas.</li>
</ul>
<h3>Cambios</h3>
<ul><li>IT: <code>host_key</code> de SFTP solo acepta huellas OpenSSH <code>SHA256:…</code>. <strong>Las instalaciones que fijan la huella con MD5 dejan de conectar hasta que se sustituye</strong> por la SHA-256 de la misma clave. <a href="/seguridad#sftp">Cómo migrar</a>.</li></ul>
<h3>Seguridad</h3>
<ul>
  <li>WebDAV con HTTP Digest prefiere un reto SHA-256 compatible y avisa cuando se usa MD5.</li>
  <li>SFTP mantiene <code>curve25519-sha256</code> como primer intercambio de claves; una prueba fija ese orden.</li>
  <li>SFTP usa sshj 0.40, que verifica las firmas Ed25519 con BouncyCastle (CVE-2020-36843).</li>
</ul>

<h2 id="v1-2-0">1.2.0</h2>
<p class="muted">Versión anterior.</p>
<ul>
  <li>Cada archivo de la lista tiene un botón ⋮ visible que abre sus acciones.</li>
  <li>Si una imagen o un PDF no se puede previsualizar, la app ofrece abrirlo con otra app en lugar de quedarse cargando o mostrar un aviso que no corresponde.</li>
  <li>Mejor estabilidad al abrir PDF dañados.</li>
  <li>Tras «Descargar en el dispositivo», el aviso muestra el nombre con el que se ha guardado el archivo cuando la app de almacenamiento lo indica.</li>
  <li>IT: un valor sí/no gestionado que no se reconoce vuelve a su valor seguro por defecto y genera un aviso <code>config_warnings</code> que nombra la clave y el valor aplicado, nunca el recibido.</li>
</ul>

<h2 id="v1-1-0">1.1.0</h2>
<p>Versión del código cuando se creó el repositorio del proyecto, el 30 de noviembre de 2026. El historial anterior no está registrado.</p>
`,
  },

  {
    id: "help",
    path: "/ayuda",
    updated: "2026-12-18",
    nav: "Ayuda",
    title: "Ayuda de Shareon: escribe al equipo desde el formulario",
    description:
      "Formulario para escribir al equipo de Shareon: un problema con la app, una duda u otra consulta. Te respondemos al correo que indiques.",
    h1: "Ayuda",
    intro: `<p>Escríbenos si algo no funciona en la app o si tienes otra consulta. El mensaje llega por correo al equipo de Shareon y te contestamos a la dirección que indiques.</p>`,
    body: `
<div class="note" role="note">
  <p>A Shareon lo mantiene un equipo pequeño. Este formulario no es un servicio de soporte formal: leemos todas las consultas, pero no podemos garantizar un plazo de respuesta.</p>
</div>

<h2 id="formulario">Tu consulta</h2>
{{helpform}}

<h2 id="antes">Antes de escribir</h2>
<ul>
  <li>Si la app no conecta con tu NAS, prueba antes con <a href="/sincronizar-android-nas-smb#no-conecta">qué comprobar según el mensaje de error</a>.</li>
  <li>Si es un problema de conexión, indica la versión de la app, la de Android y el protocolo. La pantalla Diagnóstico de la app muestra el paso que falla.</li>
  <li>No incluyas contraseñas, claves privadas, tokens ni nombres de servidor reales.</li>
  <li>Si es una vulnerabilidad, elige «Otra consulta», empieza el mensaje por «Seguridad» y no la publiques en abierto. Más en <a href="/seguridad#informar">Seguridad</a>.</li>
</ul>
<p class="muted">Qué hacemos con los datos del formulario: <a href="/privacidad#formulario-ayuda">Privacidad</a>.</p>
`,
  },

  {
    id: "privacy",
    path: "/privacidad",
    // Aviso actualizado (ADR-87: reclamación ante una autoridad de control; analítica DataBuddy Free).
    updated: "2026-12-29",
    nav: "Privacidad",
    title: "Privacidad de Shareon: qué datos guarda la app y adónde se conecta",
    description:
      "Qué guarda Shareon en tu dispositivo, a qué servidores se conecta y qué puede ver tu organización si la administra con un MDM. Sin analítica ni publicidad en la app.",
    h1: "Privacidad",
    intro: `<p>Qué guarda Shareon, adónde se conecta y qué puede ver tu organización. Esta página describe lo que hace el código de la app a fecha ${LAST_REVIEWED}.</p>`,
    body: `
<h2>Resumen</h2>
<ul>
  <li>Shareon no tiene cuentas de usuario propias ni servidores propios por los que pasen tus archivos.</li>
  <li>Las dependencias de la app no incluyen SDK de analítica, publicidad ni informes de fallos.</li>
  <li>Tus datos de conexión se quedan en el dispositivo, con los secretos cifrados.</li>
  <li>Si tu organización administra la app y activa la auditoría, recibe un registro de tus acciones.</li>
</ul>

<h2>Qué guarda la app en tu dispositivo</h2>
<ul>
  <li><strong>Conexiones</strong>: servidor, carpeta, usuario y opciones, más tus favoritos y las conexiones ocultas.</li>
  <li><strong>Secretos</strong>: contraseñas, claves privadas SSH, claves de acceso S3 y, si inicias sesión en un proveedor externo configurado por tu organización, los tokens de esa cuenta, cifrados con AES-256-GCM y una clave del Android Keystore.</li>
  <li><strong>Archivos sin conexión y vistas previas</strong>, en el espacio privado de la app.</li>
  <li><strong>Estado de sincronización</strong>: tamaños, fechas y una huella de la configuración de cada carpeta sincronizada (sin contraseñas, claves ni tokens).</li>
  <li><strong>Huellas SSH</strong> recordadas de los servidores SFTP.</li>
  <li><strong>Cola de auditoría</strong>, solo si tu organización la activa (ver abajo).</li>
</ul>
<p>Estos datos no se incluyen en la copia de seguridad de Android ni en la transferencia a otro dispositivo.</p>

<h2>A qué se conecta</h2>
<ul>
  <li>A los servidores que configuras tú o tu organización (SMB, SFTP, FTPS, FTP, WebDAV, S3). Los archivos van directamente entre el dispositivo y ese servidor.</li>
  <li>A un proveedor externo, solo si tu organización configura ese acceso por MDM e inicias sesión en él. Lo haces en la página del proveedor, así que la app no recibe tu contraseña: guarda en el dispositivo los tokens de acceso. Los archivos de esa conexión van entre el dispositivo y ese proveedor, que los trata según sus propias condiciones.</li>
  <li>Al colector de auditoría (SIEM) de tu organización, solo si lo configura con <code>audit_endpoint</code>.</li>
</ul>

<h2>Si tu organización administra la app</h2>
<ul>
  <li>Su MDM puede enviar conexiones (incluidas contraseñas o claves, que sus administradores pueden ver) y restricciones.</li>
  <li>Puede enviar tu nombre, correo, nombre del dispositivo y número de serie para rellenar variables de la configuración.</li>
  <li>Con la auditoría activada, cada acción (conectar, abrir, subir, renombrar, borrar, exportar, sincronizar…) se envía a su SIEM con usuario, correo, dispositivo, número de serie, conexión, servidor, ruta (o su hash), tamaño y resultado.</li>
  <li>La app publica a la consola MDM el estado de su configuración y de la entrega de auditoría.</li>
</ul>

<h2>Permisos de Android</h2>
<p>Lista completa de permisos que declara la app (manifiesto fusionado de la versión publicada):</p>
<ul>
  <li><strong>Internet</strong> (<code>INTERNET</code>): para conectar con tus servidores y cuentas.</li>
  <li><strong>Estado de la red</strong> (<code>ACCESS_NETWORK_STATE</code>): para que la sincronización periódica espere a una red sin límite de datos (wifi) y el envío de la auditoría espere a tener conexión.</li>
  <li><strong>Mantener el dispositivo activo</strong> (<code>WAKE_LOCK</code>): para que una tarea en segundo plano termine sin que el dispositivo se duerma a mitad.</li>
  <li><strong>Ejecutar al iniciar</strong> (<code>RECEIVE_BOOT_COMPLETED</code>): para volver a programar la sincronización periódica y los envíos de auditoría pendientes tras reiniciar el dispositivo.</li>
  <li><strong>Biometría</strong> (<code>USE_BIOMETRIC</code>): para el bloqueo opcional de la app. La comprobación la hace el sistema; la app no recibe tu huella ni tu cara.</li>
  <li><strong>Huella digital</strong> (<code>USE_FINGERPRINT</code>): lo mismo que el anterior, para versiones antiguas de Android.</li>
  <li><strong>Permiso interno de la app</strong> (<code>app.shareon.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION</code>): lo añade la biblioteca AndroidX para que solo la propia app pueda enviar avisos a sus receptores internos. No da acceso a nada tuyo y no se te pide.</li>
</ul>
<p>Los tres permisos de red y segundo plano los declara WorkManager, la biblioteca de Android que ejecuta la sincronización programada. La app no pide <code>FOREGROUND_SERVICE</code>: se elimina expresamente del manifiesto. No pide acceso a contactos, ubicación, cámara, micrófono, notificaciones ni almacenamiento.</p>

<h2>Borrar tus datos</h2>
<p>Al borrar una conexión se eliminan su contraseña, clave privada, tokens, estado de sincronización, configuración local y archivos sin conexión. Desinstalar la app elimina todo lo que guarda. Los archivos que hayas guardado tú fuera de la app no se tocan.</p>

<h2>Esta web</h2>
${websiteAnalytics}

<h2 id="formulario-ayuda">Formulario de ayuda</h2>
<ul>
  <li><strong>Qué datos recoge</strong>: tu nombre (opcional), el correo en el que quieres la respuesta, el tema que eliges y tu mensaje.</li>
  <li><strong>Para qué</strong>: solo para leer tu consulta y responderte. No se usan para publicidad ni se añaden a ninguna lista.</li>
  <li><strong>Adónde van</strong>: el servidor de esta web (Cloudflare Workers) los envía por correo electrónico, con Cloudflare Email Routing, al equipo de Shareon. La web no los guarda en ninguna base de datos. Tu correo va como dirección de respuesta para poder contestarte.</li>
  <li><strong>Protección contra el spam</strong>: el envío lo protege Cloudflare Turnstile, que carga un script de Cloudflare en esa página y analiza señales del navegador para distinguir personas de programas automáticos. Cloudflare trata esos datos según su <a href="https://www.cloudflare.com/turnstile-privacy-policy/">aviso de privacidad de Turnstile</a>. Para limitar los envíos seguidos, el servidor usa tu dirección IP de forma temporal, sin guardarla.</li>
  <li><strong>Base</strong>: tu consentimiento, que das con la casilla del formulario. Puedes retirarlo pidiendo que borremos tu consulta.</li>
  <li><strong>Cuánto tiempo</strong>: el correo se conserva el tiempo necesario para atender la consulta.</li>
  <li><strong>Tus derechos</strong>: puedes pedir acceso, rectificación o supresión de tus datos escribiendo desde el mismo formulario o respondiendo al correo que recibas.</li>
</ul>

<h2 id="responsable">Responsable y contacto</h2>
<p>Responsable del tratamiento: ${controllerSpan()}, desarrollador de ShareOn, a título personal. Para consultas de privacidad o para ejercer tus derechos, usa el <a href="/ayuda">formulario de ayuda</a>.</p>

<h2 id="reclamaciones">Reclamaciones</h2>
<p>Si consideras que el tratamiento de tus datos personales infringe el RGPD, puedes presentar una reclamación ante una autoridad de control, sin perjuicio de cualquier otro recurso. En particular, puedes acudir a la del Estado miembro donde resides habitualmente, donde trabajas o donde se haya producido la presunta infracción. Si corresponde acudir a la Agencia Española de Protección de Datos (AEPD), consulta su <a href="https://www.aepd.es/preguntas-frecuentes/13-reclamaciones/FAQ-1301-como-puedo-interponer-una-reclamacion-si-han-vulnerado-mis-datos-de-caracter-personal">guía para presentar una reclamación</a>.</p>
`,
  },
];

// Confirmación tras enviar el formulario (no indexable; fuera del sitemap y del menú).
export const helpSent = {
  title: "Consulta enviada",
  description: "Tu consulta se ha enviado al equipo de Shareon desde el formulario de ayuda.",
  h1: "Consulta enviada",
  body: `<p>Gracias. Tu mensaje se ha enviado al equipo de Shareon. Si podemos ayudarte o necesitamos más datos, te escribiremos al correo que has indicado.</p>
<p class="muted">Shareon no ofrece un servicio de soporte formal ni plazos de respuesta.</p>
<p><a href="/">Volver al inicio</a> · <a href="/ayuda">Enviar otra consulta</a></p>`,
};

export const notFound = {
  title: "Página no encontrada",
  h1: "Página no encontrada",
  body: `<p>La dirección no existe o ha cambiado. Vuelve al <a href="/">inicio</a> o consulta <a href="/para-it">Para IT</a>, <a href="/protocolos">Protocolos</a> o <a href="/seguridad">Seguridad</a>.</p>`,
};
