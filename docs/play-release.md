# Publicar en Google Play desde el Mac

`scripts/play_release.py` compila el bundle release firmado de `app.shareon` y lo publica con la Google Play Developer
API. Se ejecuta en el Mac del dueño, nunca en CI: el repositorio es público y no tiene secretos.

## Qué hace falta

| Qué | Dónde |
| --- | --- |
| `git`, `gh` con sesión iniciada, JDK 17 | `brew install gh openjdk@17` |
| SDK de Android con la plataforma 36 | `local.properties`, `ANDROID_HOME` o la carpeta de Android Studio |
| Almacén de firma y `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) | `keystore/` del clon, `--keystore-dir` o `SHAREON_KEYSTORE_DIR` |
| Claves de Dropbox, OneDrive, Box y Google Drive | `oauth.properties` del clon o variables `SHAREON_*` |
| Llave JSON de la cuenta de servicio, con permisos `600` y fuera del repositorio | `--key` o `SHAREON_PLAY_KEY` |

```bash
export SHAREON_PLAY_KEY=/ruta/privada/llave.json
export SHAREON_KEYSTORE_DIR=/ruta/a/keystore
python3 scripts/play_release.py check     # dice qué falta, sin publicar nada
```

## Uso

Con un clon limpio en la cabeza de `android`, `versionCode` nuevo y las notas al día en `whatsnew/`:

```bash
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
- `publish` compila en un clon nuevo y temporal del commit comprobado. Del clon de trabajo solo salen los ajustes locales
  (`oauth.properties`, `local.properties` y el almacén de firma, que no se copia). Se da por buena la configuración de
  Gradle del usuario.
- `publish --build-only` compila y comprueba la firma sin subir nada. Deja el bundle en `app/build/outputs/bundle/release/`.
- Todas las órdenes, también `check` y `status`, abren una edición, y Google invalida la que tuviera abierta la misma
  cuenta de servicio. El script no deja ejecutar dos a la vez en el mismo Mac; no uses la cuenta desde otro sitio.
- `halt` no retira la versión a quien ya la tiene. Para corregirla, publica otra con un `versionCode` mayor.

## Si `halt` falla

`halt` puede fallar justo cuando hace falta: si Google tiene cambios en revisión (el script no los cancela) o si hay un
`publish` u otra orden usando Google Play en ese momento. No esperes: detén el despliegue desde Play Console, en
Producción, y comprueba después el resultado con `status`.

Si el despliegue estaba limitado a unos países, Google solo admite ese límite mientras está en curso: `rollout --resume`
lo reanudaría en todos. En ese caso, reanúdalo desde Play Console.

## Cuándo se niega

- `publish`: si hay cambios sin confirmar, el commit no es la cabeza de `android` o su CI no está en verde. Lo comprueba
  antes de compilar y otra vez antes de subir. CI en verde es: `ci.yml`, `security-post-merge.yml` y la prueba en
  emulador de CircleCI terminadas con éxito, ningún otro control en rojo y ninguna incidencia `security-gate` abierta.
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
