# Web de ShareOn

Sitio estático de https://shareon.securecontacts.app, servido por un Cloudflare Worker con
Workers Static Assets. No tiene URL de workers.dev ni de vista previa (`workers_dev` y
`preview_urls` desactivados). La web no muestra ninguna dirección de correo: el contacto es el
formulario de ayuda. Español en `/` (idioma principal) e inglés en `/en/`. Sin JavaScript en línea:
hoy la web no carga ningún script propio ni analítica.

La analítica (DataBuddy) está apagada con `ANALYTICS_ENABLED = false` en `site.config.mjs`, a la
espera de la aprobación de seguridad: sin cargador, sin aviso y sin databuddy.cc en la CSP. Para
activarla: cambia ese valor a `true`, ejecuta `npm run build` y abre un PR. Encendida, el único script
propio es el cargador `/assets/analytics-consent.js`, que mantiene DataBuddy
(plan Free, fijado con SRI, `cdn.databuddy.cc`, eventos a `basket.databuddy.cc`) desactivado por
defecto y solo lo carga tras aceptación expresa; nunca se carga en el formulario de ayuda ni en sus
confirmaciones (`/ayuda`, `/ayuda/enviada`, `/en/help`, `/en/help/sent`). Cloudflare Turnstile solo
en el formulario de ayuda (`/ayuda`, `/en/help`).

Desplegar, previsualizar y volver atrás: [RUNBOOK.md](RUNBOOK.md).

## Estructura

| Ruta | Qué es |
| --- | --- |
| `site.config.mjs` | Origen, dirección de contacto, versión, fecha de revisión y el interruptor de la analítica (`ANALYTICS_ENABLED`). |
| `content/es.mjs`, `content/en.mjs` | Texto de cada página. Solo hechos del repositorio (README, CHANGELOG, SECURITY, whatsnew) o del código. |
| `src/site.css` | Estilos. Van en línea en cada página; su hash entra en la CSP. |
| `scripts/build.mjs` | Genera `public/` y `src/csp-hashes.js`, y, con la analítica encendida, copia el cargador a `/assets/analytics-consent.js`. Sin dependencias. |
| `src/analytics-consent.js` | Aviso de consentimiento y cargador dinámico de DataBuddy (solo tras «Aceptar», sin GPC ni en páginas de ayuda). Solo se publica con `ANALYTICS_ENABLED`. |
| `media-src/`, `scripts/images.sh`, `media/` | Imágenes de origen, cómo se optimizan y el resultado (WebP, JPEG Open Graph 1200×630, iconos). |
| `public/` | **Generado**: lo que sirve el Worker. Se versiona para que el despliegue no dependa del build. |
| `src/worker.js`, `src/headers.js` | cualquier `*.workers.dev` → dominio propio (301, por si acaso), http → https, 301 al normalizar URL, cabeceras de seguridad y de caché, 405 para métodos que no son GET/HEAD. |
| `src/help.js`, `src/help-form.js` | Formulario de ayuda: GET con el widget de Turnstile, POST que valida (Turnstile, longitudes, correo, campo trampa, tasa por IP) y envía la consulta con el binding `send_email`; 303 a la confirmación. El destino es un secreto, nunca el repositorio (RUNBOOK.md). |
| `src/verification.js` | `/googlea261a31bdc968f89.html` (verificación de Google Search Console), servida por el worker; no está en `public/` ni en el sitemap. |
| `wrangler.jsonc` | Worker `shareon-web`: dominio propio `shareon.securecontacts.app` (`custom_domain`), sin workers.dev ni vistas previas. |
| `tests/unit/` | Worker con un ASSETS falso y comprobaciones del HTML generado (SEO, enlaces, JSON-LD). |
| `tests/e2e/` | Contra `wrangler dev` o el dominio propio: cabeceras, redirecciones, 404, rastreo de enlaces. |
| `tests/browser/` | Prueba opcional en Chrome real (CDP): con la analítica apagada, sin aviso ni peticiones a terceros salvo Turnstile en ayuda; encendida, consentimiento, CSP, foco y tráfico de red. |

Páginas: inicio, guía de NAS por SMB (`/sincronizar-android-nas-smb`, `/en/sync-android-nas-smb`), para IT (configuración gestionada), seguridad, protocolos (con anclas `#smb`, `#sftp`,
`#ftps`, `#ftp`, `#webdav`, `#s3`), cambios, ayuda (formulario), privacidad y 404, en los dos idiomas,
más la confirmación del formulario (`/ayuda/enviada`, `/en/help/sent`, noindex y fuera del sitemap).

## Trabajar en local

```bash
cd web
npm ci
npm run build          # regenera public/ y src/csp-hashes.js
npm run validate       # html-validate
npm test               # worker + HTML generado
npm run dev            # wrangler dev en http://127.0.0.1:8797 (ver nota abajo)
npm run test:e2e       # en otra terminal, con dev en marcha
npm run test:browser   # opcional: Chrome headless vía CDP, con dev en marcha (CHROME_BIN si no está en /Applications)
```

`npm run dev` pasa `--infer-origin-from-routes=false`: con la ruta del dominio propio en
`wrangler.jsonc`, `wrangler dev` haría que el worker viera siempre `http://shareon.securecontacts.app`
como URL y lo redirigiría todo a https. Con la opción, el worker ve el `Host` real de la petición.
También pasa con `--var` las claves de prueba públicas de Turnstile (siempre aceptan) y un destino
ficticio: en local el binding `send_email` no envía nada, escribe el mensaje en la consola y en
`.wrangler/tmp/email/`.

Después de cambiar `content/`, `src/site.css`, `site.config.mjs` o `media/`, ejecuta `npm run build`
y haz commit de `public/` y `src/csp-hashes.js`. La CI (`.github/workflows/web.yml`) falla si no
están al día.

## Reglas del contenido

- Guía de NAS: los nombres de botones y mensajes se copian del código de la versión publicada
  (`app/`, `core/`). Al publicar otra versión, compruébalos de nuevo. Los pasos se escriben una sola
  vez (`howto` en `content/*.mjs`) y de ahí salen la lista visible y el HowTo de JSON-LD.
- El único precio admitido es el que publica la ficha de Google Play (`PLAY_PRICE`, hoy 0).
- Nada inventado: sin otros precios, clientes, certificaciones ni versiones Premium. Si algo no está en el
  repositorio, no va en la web.
- ShareOn está en Producción de Google Play (`VERSION` y `PLAY_URL` en `site.config.mjs`): la llamada a
  la acción es «Ver en Google Play».
- Cada página ES tiene su par EN con el mismo `id` en `content/*.mjs`; el build falla si falta uno.

## Línea base

- HTML válido, `lang`, un solo `h1`, descripción, canonical, `hreflang` es/en/x-default, Open Graph y
  Twitter con imagen 1200×630, JSON-LD (Organization, WebSite, SoftwareApplication con enlace a
  Google Play y su precio, sin valoraciones, WebPage, BreadcrumbList, HowTo en la guía de NAS y
  FAQPage donde hay preguntas frecuentes).
- `robots.txt`, `sitemap.xml` con alternates, `/.well-known/security.txt`, `llms.txt`, `favicon.ico`,
  `apple-touch-icon.png`, `icon-192.png`.
- Cabeceras: HSTS, CSP sin `unsafe-*` (`script-src 'none'`, estilos por hash; en `/ayuda` y
  `/en/help`, `script-src` y `frame-src` de `challenges.cloudflare.com` y `form-action 'self'`), `nosniff`,
  `Referrer-Policy`, `Permissions-Policy`, `frame-ancestors 'none'` y `X-Frame-Options: DENY`.
- Caché: `/assets/*-<hash>.*` un año `immutable`; HTML `max-age=0, must-revalidate`; resto 1 h.
- Accesibilidad: enlace para saltar al contenido, foco visible, contraste AA, tablas con encabezados,
  imágenes con `alt`, `width` y `height`. Formulario con etiquetas, campos obligatorios marcados,
  errores en un resumen `role="alert"` que recibe el foco y en cada campo (`aria-invalid`,
  `aria-describedby`).
