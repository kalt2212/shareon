# RUNBOOK: web de Shareon

Worker `shareon-web` en Cloudflare (`account_id` en `wrangler.jsonc`).
URL: https://shareon.securecontacts.app (dominio propio, `routes` con `custom_domain` en
`wrangler.jsonc`; la zona `securecontacts.app` está en la misma cuenta). Es la única URL del sitio:
`workers_dev: false` y `preview_urls: false`, así que no hay
URL de workers.dev ni URL de vista previa por versión. Si alguna petición
llegara por un host `*.workers.dev`, el worker la redirige (301) al dominio propio.

La web no muestra ninguna dirección de correo: el contacto es el formulario de ayuda (`/ayuda`,
`/en/help`), también en `/.well-known/security.txt`.

**Quién despliega:** un mantenedor, después de la revisión y la fusión en `android`. Nadie despliega
desde una rama de trabajo. Todos los comandos se ejecutan en `web/` con `wrangler` autenticado
(`npx wrangler whoami`).

## Antes de desplegar

1. En `android` actualizado: `npm ci && npm run check:build && npm run validate && npm test`.
2. `npm run dev` y, en otra terminal, `npm run test:e2e`. O todo junto sobre un commit:
   `web/scripts/ci-local.sh` (ver «CI local cuando Actions no está disponible»).
3. Formulario de ayuda: los secretos `SUPPORT_DESTINATION`, `TURNSTILE_SITE_KEY` y
   `TURNSTILE_SECRET_KEY` existen en el worker (`npx wrangler secret list`). Sin ellos el formulario
   se muestra como «no disponible» y no envía nada. Ver «Formulario de ayuda».

## Primer despliegue con dominio propio

`npx wrangler deploy` crea el dominio propio: Cloudflare añade el registro DNS de
`shareon.securecontacts.app` en la zona y emite el certificado. Antes, comprueba en
**securecontacts.app → DNS → Records** que no existe ya un registro `shareon` (si existe,
`wrangler deploy` falla; bórralo solo si no lo usa nada más).

`wrangler versions deploy` no aplica `routes`, `workers_dev` ni `preview_urls`: si promueves con
`versions deploy`, ejecuta también `npx wrangler triggers deploy`, o usa `npx wrangler deploy`.

### Desactivar workers.dev (primer despliegue de este cambio)

`npx wrangler deploy` (o `npx wrangler triggers deploy`) aplica `workers_dev: false` y
`preview_urls: false`: la URL de workers.dev y las de vista previa dejan de responder. Compruébalo en
Cloudflare → **Workers & Pages → shareon-web → Settings → Domains & Routes**: solo debe quedar
`shareon.securecontacts.app` (workers.dev y Preview URLs desactivados).

Después, en Google Search Console, la propiedad válida es `https://shareon.securecontacts.app` (el
fichero de verificación se sirve ahí) con el sitemap `https://shareon.securecontacts.app/sitemap.xml`.
Si existía una propiedad de workers.dev, elimínala: esa URL ya no existe.

## Revisar antes de promover

No hay URL de vista previa. La revisión se hace en local, sobre el commit que se va a desplegar:

```bash
web/scripts/ci-local.sh <sha>       # mismos pasos que la CI, contra wrangler dev
```

Para mirar el sitio a mano: `npm run dev` y abre http://127.0.0.1:8797.

## Desplegar

En un solo paso desde `android` actualizado (versión, rutas y desactivación de workers.dev):

```bash
npx wrangler deploy --message "web: <commit>"
```

O subir la versión y promoverla al 100 %:

```bash
npx wrangler versions upload --message "web: <commit>"
npx wrangler versions deploy <version-id>@100% --message "web: <commit>"
npx wrangler triggers deploy        # si cambió routes, workers_dev o preview_urls
```

Después:

```bash
BASE_URL=https://shareon.securecontacts.app npm run test:e2e
curl -sI http://shareon.securecontacts.app/ | grep -iE '^(HTTP|location)'                  # 301 a https
curl -s https://shareon.securecontacts.app/googlea261a31bdc968f89.html                     # 200
```

## Volver atrás

```bash
npx wrangler deployments list            # versiones desplegadas, la más reciente arriba
npx wrangler rollback                    # vuelve a la versión anterior
npx wrangler rollback <version-id> --message "motivo"   # a una versión concreta
```

`rollback` no cambia el repositorio: abre después un PR que revierta el commit, o el siguiente
despliegue volverá a publicar el contenido retirado. Verifica con el mismo `npm run test:e2e`.

`rollback` solo cambia el código: el dominio propio y la desactivación de workers.dev y de las
vistas previas no forman parte de la versión y se mantienen. No vuelvas a activar workers.dev para
arreglar una incidencia; si el dominio propio falla, el sitio no tiene URL alternativa.

### Retirar el dominio propio

1. Cloudflare → **Workers & Pages → shareon-web → Settings → Domains & Routes**: quita
   `shareon.securecontacts.app`. Cloudflare borra el registro DNS que creó. El sitio deja de estar
   publicado (no hay workers.dev).
2. PR que quite `routes` de `wrangler.jsonc`, para que el siguiente `wrangler deploy` no vuelva a
   crear el dominio.

## Formulario de ayuda

`/ayuda` y `/en/help` envían la consulta por correo con el binding `send_email` (Cloudflare Email
Routing de `securecontacts.app`). Ninguna dirección personal está en el repositorio ni se muestra en
la web: el destino es un secreto del worker.

| Nombre | Tipo | Qué es |
| --- | --- | --- |
| `SUPPORT_DESTINATION` | Secreto | Dirección que recibe las consultas. Debe estar **verificada** en Email Routing. |
| `TURNSTILE_SITE_KEY` | Secreto | Site key del widget de Turnstile (es pública en la página, pero se gestiona aquí, no en el repositorio). |
| `TURNSTILE_SECRET_KEY` | Secreto | Secret key del mismo widget. |
| `SUPPORT_EMAIL` | Binding `send_email` (`wrangler.jsonc`) | Solo puede enviar desde `ayuda-web@securecontacts.app` (`allowed_sender_addresses`). |
| `HELP_RATE_LIMIT` | Binding `ratelimits` (`wrangler.jsonc`) | 5 envíos por minuto y por IP (`namespace_id` `1001`). |

El correo llega con remitente `ayuda-web@securecontacts.app`, `Reply-To` con el correo de quien
escribe y asunto `[ShareOn ayuda] <tema>` (tema en español: «Problema con la app», «Otra
consulta»), para filtrarlo. Responder al correo contesta a quien escribió.

### 1. Dirección de destino (Email Routing)

1. Cloudflare → **securecontacts.app → Email → Email Routing → Destination addresses**: la
   dirección que recibirá las consultas aparece como **Verified**. Si no, añádela y confirma el
   correo de verificación.
2. Email Routing está activado en la zona (**Email Routing → Overview: Enabled**). El remitente
   `ayuda-web@securecontacts.app` no necesita una regla de enrutamiento: solo se usa para enviar.
3. Crea el secreto (te pide el valor por la terminal; no lo escribas en un comando ni en un
   fichero):

   ```bash
   npx wrangler secret put SUPPORT_DESTINATION
   ```

### 2. Widget de Turnstile (gratis)

1. Cloudflare → **Turnstile → Add widget**: nombre `shareon-web ayuda`, hostname
   `shareon.securecontacts.app`, modo **Managed**. (No hay URL de vista previa que añadir; en local
   se usan las claves de prueba.)
2. Copia el **Site Key** y el **Secret Key** y créalos como secretos (pegando el valor cuando lo
   pida):

   ```bash
   npx wrangler secret put TURNSTILE_SITE_KEY
   npx wrangler secret put TURNSTILE_SECRET_KEY
   ```

`wrangler secret put` publica al momento una versión nueva con el mismo código. Para que el
secreto entre solo con la próxima versión, usa `npx wrangler versions secret put <NOMBRE>` y
despliega después esa versión. `npx wrangler secret list` muestra los nombres, nunca los valores.

En local no hace falta nada: `npm run dev` usa las claves de prueba públicas de Turnstile y un
destino ficticio, y el binding simulado no envía correo.

### 3. Comprobar después de desplegar

1. `BASE_URL=https://shareon.securecontacts.app npm run test:e2e` (fuera de local no envía ningún
   correo: solo prueba errores y el campo trampa).
2. Envía una consulta real desde https://shareon.securecontacts.app/ayuda y comprueba que llega al
   destino con el asunto `[ShareOn ayuda] …`, el remitente `ayuda-web@securecontacts.app` y el
   `Reply-To` correcto. Repite en `/en/help`.
3. Si no llega: la página muestra «No se ha podido enviar la consulta» (502). Con
   `npx wrangler tail` verás `help: envío fallido (<código>)`; por ejemplo,
   `E_RECIPIENT_NOT_ALLOWED` (destino no verificado) o `E_SENDER_NOT_VERIFIED`. El registro nunca
   incluye el destino ni los datos de la consulta.

### Desactivar el formulario sin desplegar código

```bash
npx wrangler secret delete SUPPORT_DESTINATION
```

El formulario pasa a «no disponible» y el POST responde 503 sin enviar nada. Para reactivarlo,
vuelve a crear el secreto.

## Responsable de la privacidad

El apartado «Responsable y contacto» de `/privacidad` y `/en/privacy` muestra el nombre de
`CONTROLLER_NAME` (`content/controller.mjs`), una vez por idioma, dentro de
`<span data-nosnippet>`. Mientras valga el marcador `[[NOMBRE_RESPONSABLE]]`:

- `npm run build` y `npm run check:build` fallan (modo publicación, el de la CI).
- `npx wrangler deploy`, `versions upload` y `dev` fallan: `wrangler.jsonc` ejecuta
  `scripts/publish-guard.mjs`, que también rechaza un `public/` con el marcador.
- Solo el modo borrador lo admite: `WEB_BUILD_MODE=draft` (`npm run build:draft`,
  `web/scripts/ci-local.sh --draft`). No se despliega nada construido en ese modo.

Para rellenarlo: cambia solo el valor de `CONTROLLER_NAME`, ejecuta `npm run build` (sin
`WEB_BUILD_MODE`) y haz commit de `content/controller.mjs` y `public/`.

## CI local cuando Actions no está disponible

Si GitHub Actions no arranca, ejecuta en local los
mismos pasos de `.github/workflows/web.yml` sobre el commit head de la PR y publica el resultado
como comentario en la PR. No sustituye a la CI para siempre: en cuanto Actions vuelva, la PR debe
pasar allí.

```bash
git fetch origin
git checkout <rama-de-la-PR> && git pull --ff-only
web/scripts/ci-local.sh            # o: web/scripts/ci-local.sh <sha>
web/scripts/ci-local.sh --draft    # modo borrador (marcador del responsable)
```

El script crea una copia limpia del commit (`git worktree` temporal, sin cambios locales) y
ejecuta, como la CI: `npm ci --no-audit --no-fund`, `npm run check:build`, `npm run validate`,
`npm test`, `npm run dev` en segundo plano y `npm run test:e2e`. Para en el primer fallo y deja el
registro completo en la ruta que imprime al final. Usa Node 22, como la CI (avisa si no).

Comentario en la PR (copia el SHA y el resumen de cada paso del registro):

```bash
gh pr comment <número> --body-file <fichero con el resumen>
```

Incluye: SHA probado, versión de Node, cada orden y su resultado (`# tests`, `# pass`, `# fail`
de `npm test` y de `npm run test:e2e`, y que `check:build` y `validate` no dieron salida de
error). Si el head cambia, repite y comenta otra vez.

## Problemas conocidos

- `wrangler dev` reescribe el esquema de la cabecera `Location` al suyo (http) cuando el host
  coincide con el de la petición. La redirección a https la comprueban las pruebas unitarias; en
  local solo se comprueba el 301, el host y la ruta.
- Sin `--infer-origin-from-routes=false` (ya está en `npm run dev`), `wrangler dev` presenta todas
  las peticiones como `http://shareon.securecontacts.app` por la ruta del dominio propio, y todo
  responde 301 a https.
- Workers Static Assets sirve `/404.html` como 301 a `/404`; las rutas desconocidas reciben la
  página 404 con estado 404.
- Cada ejecución de `npm run test:e2e` hace 3 envíos del formulario que cuentan para el límite de 5
  por minuto y por IP: si la repites seguida contra el mismo servidor, espera un minuto.
- El binding `send_email` sin plan de pago (o sin dominio de envío dado de alta en Email Service)
  solo entrega a direcciones verificadas en Email Routing: por eso el destino tiene que estar
  verificado.
- Si una página nueva o un cambio de CSS no se ve: falta `npm run build` (la CSP bloquea un
  `<style>` cuyo hash no está en `src/csp-hashes.js`).
