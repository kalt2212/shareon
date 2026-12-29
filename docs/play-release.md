# Publicar en Google Play desde el Mac

CircleCI compila el bundle release de `app.shareon` sin firmar. `scripts/play_release.py`, en el Mac del dueño, lo
descarga, comprueba que sale del commit verificado, lo firma y lo publica con la Google Play Developer API. La llave de
firma y la de Google Play no salen del Mac: nunca van a GitHub ni a CircleCI.

## Qué hace falta en el Mac

| Qué | Dónde |
| --- | --- |
| `git`, `gh` con sesión iniciada, JDK 17 (para firmar; no hace falta el SDK de Android) | `brew install gh openjdk@17` |
| Almacén de firma y `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) | `keystore/` del clon, `--keystore-dir` o `SHAREON_KEYSTORE_DIR` |
| Llave JSON de la cuenta de servicio, con permisos `600` y fuera del repositorio | `--key` o `SHAREON_PLAY_KEY` |

```bash
export SHAREON_PLAY_KEY=/ruta/privada/llave.json
export SHAREON_KEYSTORE_DIR=/ruta/a/keystore
python3 scripts/play_release.py check     # dice qué falta, sin publicar nada
```

## Uso

Con un clon limpio en la cabeza de `android`, `versionCode` nuevo y las notas al día en `whatsnew/`:

```bash
python3 scripts/play_release.py build                                     # compila en CircleCI; espera a que acabe
python3 scripts/play_release.py publish                                   # pruebas internas
python3 scripts/play_release.py promote --track production --rollout 10   # la misma versión, al 10 % de producción
python3 scripts/play_release.py rollout 50                                # ampliar
python3 scripts/play_release.py halt                                      # detener, si algo va mal
python3 scripts/play_release.py rollout 50 --resume                       # reanudar
python3 scripts/play_release.py rollout 100                               # completar; después ya no se puede detener
python3 scripts/play_release.py status                                    # versiones de cada canal
```

- `publish --track production --rollout 10` sube directamente a producción. Google no admite dos veces el mismo
  `versionCode`: si la versión ya está en pruebas, usa `promote`.
- `publish` toma la versión, las notas y la configuración de CircleCI de un clon nuevo y temporal del commit comprobado, no
  de la copia de trabajo.
- `publish --sign-only` descarga, firma y comprueba la firma sin subir nada. Deja el bundle en
  `app/build/outputs/bundle/release/`.
- Todas las órdenes menos `build` y `publish --sign-only`, también `check` y `status`, abren una edición, y Google invalida la que tuviera abierta la misma
  cuenta de servicio. El script no deja ejecutar dos a la vez en el mismo Mac; no uses la cuenta desde otro sitio.
- `halt` no retira la versión a quien ya la tiene. Para corregirla, publica otra con un `versionCode` mayor.

## Confirmación del estado real en Google Play

`status` muestra la configuración de pistas y el porcentaje, no el estado de la revisión. Para verificar un
candidato en el circuito automático desde el Mac, pregunta por su código exacto sin abrir una edición:

```bash
python3 scripts/play_release.py review-status --track internal --version-code 7 --require-published
python3 scripts/play_release.py review-status --track production --version-code 7
```

`PUBLISHED` confirma disponibilidad en la pista, no un porcentaje determinado ni que el despliegue no esté detenido.
`IN_REVIEW` o `APPROVED_NOT_PUBLISHED` no significan que ya esté disponible. Si no está autorizado el endpoint o el
código no se puede distinguir, el comando falla; no se debe inferir la publicación a partir del estado del pipeline.
Esta consulta no sube ni promociona nada. La firma y el acceso de publicación siguen en el Mac.

El turno automático de Orca solo procesa candidatos futuros aprobados (código mayor que 7). Desde el Mac, llama a
`promote --track production --rollout 100 --expected-commit <SHA completo> --expected-version-code <código>`
solo después de verificar en Linear el QA independiente y la prueba real de internas para ese commit, código y AAB.
El comando vuelve a validar CI, origen en internas y estado de publicación, y se detiene si ya hay un despliegue o
borrador en producción. No compila ni sube otro bundle.

Esa promoción publica para todos de una vez: no hay despliegue escalonado, así que `halt` ya no puede detenerla. Si la
versión sale mal, la única salida es publicar otra con un `versionCode` mayor. Solo admite el 100 %. A mano, sin las dos
opciones `--expected-*`, `promote` sigue exigiendo un porcentaje menor que 100 y `rollout 100` completa un despliegue en curso.

## La compilación en CircleCI

`build` pone la etiqueta `release-build-<12 primeros caracteres del commit>` en la cabeza de `android`, si su CI está en
verde. Esa etiqueta es lo único que lanza el trabajo `release-bundle` de `.circleci/config.yml`: no corre en ninguna rama.
Cada ejecución tarda unos 14 minutos y gasta unos 142 créditos del plan gratuito (máquina mediana, 10 por minuto).

El trabajo guarda dos ficheros: `app-release.aab`, sin firmar, y `release.json`, con el commit, el hash SHA-256 y los
nombres de las nubes incluidas. Son públicos, como todo lo de este repositorio en CircleCI, y caducan.

- Mientras compila, `publish` se niega, porque ese control del commit aún no está en verde.
- Si falla o los ficheros han caducado, repite el trabajo desde la web de CircleCI (*Rerun*). `build` no sirve para
  repetir: la etiqueta ya existe. No uses *Rerun job with SSH*: quien entra puede cambiar lo que se compila y el script no
  lo detecta.

### Claves de Dropbox, OneDrive, Box y Google Drive

Sin ellas la compilación no falla: la app sale sin esas cuentas y `publish` exige `--without-cloud`. Una empresa puede
configurar las suyas de Dropbox, OneDrive y Box por MDM.

Para incluirlas, el dueño las guarda como ajuste privado de CircleCI, nunca en el repositorio:

1. En CircleCI, *Organization Settings → Contexts*, crear el contexto `shareon-release`.
2. Añadir solo las variables que se quieran activar: `SHAREON_DROPBOX_APP_KEY`, `SHAREON_ONEDRIVE_CLIENT_ID`,
   `SHAREON_BOX_CLIENT_ID`, `SHAREON_BOX_CLIENT_SECRET` y `SHAREON_GDRIVE_ENABLED` (`true`).
3. Con un PR, añadir `context: shareon-release` a `release-bundle` en el flujo `release`. Antes no: si el contexto no
   existe, el trabajo no arranca.

Un contexto las da solo a ese trabajo; como variables del proyecto las recibirían también las pruebas de cada rama. No
actives *Pass secrets to builds from forked pull requests*. Aun así, las claves quedan dentro del bundle, que es público, y
de la app: cualquiera puede extraerlas, también el secreto de Box.

## Si `halt` falla

`halt` puede fallar justo cuando hace falta: si Google tiene cambios en revisión (el script no los cancela) o si hay un
`publish` u otra orden usando Google Play en ese momento. No esperes: detén el despliegue desde Play Console, en
Producción, y comprueba después el resultado con `status`.

Si el despliegue estaba limitado a unos países, Google solo admite ese límite mientras está en curso: `rollout --resume`
lo reanudaría en todos. En ese caso, reanúdalo desde Play Console.

## Cuándo se niega

- `publish`: si hay cambios sin confirmar, el commit no es la cabeza de `android` o su CI no está en verde. Lo comprueba
  antes de descargar y otra vez antes de subir. CI en verde es: `ci.yml`, `security-post-merge.yml` y la prueba en
  emulador de CircleCI terminadas con éxito, ningún otro control en rojo y ninguna incidencia `security-gate` abierta.
- `publish`: si CircleCI no tiene una compilación en verde de ese commit, lanzada por su etiqueta y con el
  `.circleci/config.yml` del propio commit; o si el commit de `release.json`, el hash del fichero o el commit que el plugin
  de Android escribe dentro del bundle no coinciden. El hash detecta una descarga dañada; que el fichero sale de ese commit
  lo dice CircleCI, así que la confianza está en su servicio y en quien puede escribir en este proyecto.
- `promote`: si el commit que `publish` dejó en el nombre de la versión no está en `android` o su CI ya no está en verde.
  No exige que siga siendo la cabeza, para poder publicar justo lo que se ha probado.
- Producción sin porcentaje, con otro despliegue en curso o sin una versión completa sobre la que escalonar.
- Si Google tiene cambios en revisión: el script falla en vez de cancelarlos.

Los cambios van en una edición de Google Play que solo se aplica al confirmarla. Si algo falla antes, se borra y no
se publica nada. Si falla la propia confirmación, mira `status` antes de repetir.

## Pruebas

```bash
python3 scripts/test_play_release.py   # sin credenciales ni red
```

CI no las ejecuta.
