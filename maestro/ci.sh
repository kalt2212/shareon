#!/bin/bash
# ci.sh <orden>: lo que CircleCI hace alrededor de los guiones para no confundir el emulador con la app.
#   sin-cambios      0 si la app es la misma que ya pasó en verde en un commit anterior; 1 si hay que probarla
#   listo <segundos> espera a que el emulador esté desocupado y sin avisos del sistema, como mucho ese tiempo
#   flujos <guion>.. pasa los guiones en orden y repite una vez el que falle por causa del emulador
# Las causas quedan en build/maestro/causas.txt. Pruebas, sin emulador: test-ci.sh.
set -u

AQUI=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd) || exit 3
REGISTROS=${REGISTROS:-$(dirname "$AQUI")/build/maestro}
SERIAL=${SERIAL:-emulator-5554}
APP_ID=${APP_ID:-app.shareon}
ADB=${ADB:-adb}
EJECUTAR=${EJECUTAR:-$AQUI/ejecutar.sh}
PAUSA=${PAUSA:-5}
# macOS no trae timeout; allí solo se usa en las pruebas.
command -v timeout >/dev/null || timeout() { shift; "$@"; }

en_dispositivo() { timeout 30 "$ADB" -s "$SERIAL" shell "$1" </dev/null 2>/dev/null | tr -d '\r'; }

# avisos: ventanas «no responde» o «se ha cerrado» que hay en pantalla, con el proceso al que se refieren.
avisos() { en_dispositivo "dumpsys window windows" | grep -oE 'Application (Not Responding|Error): [A-Za-z0-9._:]+' | sort -u; }
es_de_la_app() { grep -qE ": ${APP_ID//./[.]}(:.*)?$"; }

# cerrar_avisos: pulsa Esperar (o Cerrar, si no hay otro botón) en los avisos del sistema.
# Los de la app no se tocan: son un fallo suyo y tienen que verse. Entonces devuelve 2.
cerrar_avisos() {
  local aviso xml marco boton intento
  for intento in 1 2 3 4; do
    aviso=$(avisos)
    [ -n "$aviso" ] || return 0
    if es_de_la_app <<<"$aviso"; then echo "Aviso de la app en pantalla: $aviso"; return 2; fi
    echo "Aviso del sistema en pantalla, se cierra: $aviso"
    # Sin el volcado anterior: si este falla, no se pulsa donde estaba otro aviso.
    xml=$(en_dispositivo "rm -f /data/local/tmp/aviso.xml; uiautomator dump /data/local/tmp/aviso.xml >/dev/null 2>&1 && cat /data/local/tmp/aviso.xml")
    for boton in aerr_wait aerr_close; do
      marco=$(grep -oE "resource-id=\"android:id/$boton\"[^>]*bounds=\"[^\"]*\"" <<<"$xml" | head -n 1 | sed 's/.*bounds="//' | tr -c '0-9\n' ' ')
      [ -z "$marco" ] || break
    done
    if [ -n "$marco" ]; then
      # shellcheck disable=SC2086
      set -- $marco
      en_dispositivo "input tap $((($1 + $3) / 2)) $((($2 + $4) / 2))"
    fi
    sleep "$PAUSA"
  done
  [ -z "$(avisos)" ] || { echo "No se ha podido cerrar el aviso del sistema"; return 1; }
}

# cpu: tiempo total y tiempo libre del emulador desde que arrancó.
cpu() { en_dispositivo "cat /proc/stat" | awk '$1 == "cpu" { for (i = 2; i <= 9; i++) t += $i; print t, $5 + $6; exit }'; }

# listo <segundos>: tres muestras seguidas con media CPU libre y sin avisos. Si no llega, lo dice y sigue:
# el guion puede pasar igual, y si falla por esto se repite.
listo() {
  local limite=$((SECONDS + $1)) inicio=$SECONDS seguidas=0 antes ahora libre='?'
  antes=$(cpu)
  while [ "$SECONDS" -lt "$limite" ]; do
    sleep "$PAUSA"
    ahora=$(cpu)
    libre=$(awk -v a="$antes" -v b="$ahora" 'BEGIN { if (split(a, x, " ") == 2 && split(b, y, " ") == 2 && y[1] > x[1]) print int(100 * (y[2] - x[2]) / (y[1] - x[1])); else print "?" }')
    antes=$ahora
    if [ -n "$(avisos)" ]; then cerrar_avisos; seguidas=0; antes=$(cpu); continue; fi
    if [ "$libre" != '?' ] && [ "$libre" -ge 50 ]; then seguidas=$((seguidas + 1)); else seguidas=0; fi
    if [ "$seguidas" -ge 3 ]; then echo "Emulador listo en $((SECONDS - inicio))s: CPU libre al $libre %, sin avisos"; return 0; fi
  done
  echo "AVISO: el emulador sigue ocupado tras $1s (CPU libre: $libre %); se continúa"
}

# causa <código de ejecutar.sh> <registro> <carpeta de Maestro>: "EMULADOR: ..." o "APP: ...".
# Solo es del emulador con una prueba de ello. En la duda es de la app, y no se repite.
causa() {
  local rc=$1 registro=$2 carpeta=$3 aviso texto
  aviso=$(avisos)
  if es_de_la_app <<<"$aviso"; then echo "APP: $aviso"; return; fi
  texto=$(timeout 60 "$ADB" -s "$SERIAL" logcat -d -b main,system,crash </dev/null 2>/dev/null |
    grep -aE "ANR in ${APP_ID//./[.]}|Process: ${APP_ID//./[.]}[,: ]|>>> ${APP_ID//./[.]}[: ]" | head -n 1)
  if [ -n "$texto" ]; then echo "APP: se cerró o dejó de responder: $texto"; return; fi
  if [ "$(timeout 10 "$ADB" -s "$SERIAL" get-state </dev/null 2>/dev/null | tr -d '\r')" != device ]; then
    echo "EMULADOR: adb no llega al dispositivo"; return
  fi
  case $rc in
    4) echo "EMULADOR: no respondió a una consulta de adb"; return;;
    6) ;;
    *) echo "APP: el resultado no es el esperado (código $rc)"; return;;
  esac
  if [ -n "$aviso" ]; then echo "EMULADOR: aviso del sistema en pantalla: $aviso"; return; fi
  # La pantalla que guardó Maestro al fallar, por si el aviso ya no está.
  texto=$(grep -rhoiE "\"[^\"]*(isn.t responding|keeps stopping|has stopped|no responde)[^\"]*\"" "$carpeta" --include='step-*.json' 2>/dev/null | sort -u | head -n 1)
  if [ -n "$texto" ]; then
    if grep -qi shareon <<<"$texto"; then echo "APP: $texto"; else echo "EMULADOR: aviso del sistema en pantalla: $texto"; fi
    return
  fi
  # Maestro llegó a abrir el guion pero no ejecutó ni un paso: su controlador no arrancó y la app no se tocó.
  if grep -q '> Flow ' "$registro" && ! grep -qE '[.]{3} (COMPLETED|FAILED|WARNED|SKIPPED)' "$registro"; then
    texto=$(timeout 60 "$ADB" -s "$SERIAL" logcat -d -s TestRunner:E </dev/null 2>/dev/null | grep -a 'Caused by:' | tail -n 1 | sed 's/.*Caused by: //')
    echo "EMULADOR: el controlador de Maestro no arrancó${texto:+: $texto}"; return
  fi
  echo "APP: el guion falló sin rastro de un fallo del emulador"
}

# app_colgada <guion>: si hay un aviso de la app en pantalla, lo apunta como fallo. Abrirla otra vez lo taparía.
app_colgada() {
  cerrar_avisos
  [ $? -eq 2 ] || return 1
  anotar "CAUSA $1: APP: $(avisos)"
  anotar "RESULTADO $1: FALLO, por APP"
  en_dispositivo "am force-stop $APP_ID"
}

anotar() { echo "$1" | tee -a "$REGISTROS/causas.txt"; }

flujos() {
  local guion intento nombre rc motivo fallos=0
  mkdir -p "$REGISTROS" || exit 3
  for guion in "$@"; do
    for intento in 1 2; do
      if app_colgada "$guion"; then fallos=1; break; fi
      nombre=$(date +%Y%m%d-%H%M%S)-$$-$intento
      rc=0
      INTENTO=$intento SUFIJO=$nombre bash "$EJECUTAR" "$guion" ci </dev/null || rc=$?
      if [ "$rc" -eq 0 ]; then
        [ "$intento" -eq 1 ] || anotar "RESULTADO $guion: correcto al repetirlo; el primer fallo era del emulador"
        break
      fi
      tail -n 60 "$REGISTROS/ci-$nombre-$guion.txt"
      motivo=$(causa "$rc" "$REGISTROS/ci-$nombre-$guion.txt" "$REGISTROS/ci-$nombre-$guion")
      anotar "CAUSA $guion (intento $intento): $motivo"
      case $intento-$motivo in
        1-EMULADOR:*) echo "Se repite $guion una vez"; en_dispositivo "settings put system user_rotation 0"; listo "${ESPERA:-60}";;
        *) anotar "RESULTADO $guion: FALLO, por ${motivo%%:*}"; fallos=1
          # Su aviso, si lo hay, no debe contar como fallo del guion siguiente.
          en_dispositivo "am force-stop $APP_ID"; break;;
      esac
    done
    # Sin la conexión que crea preparar, los demás no pueden pasar.
    if [ "$fallos" -eq 1 ] && [ "$guion" = preparar ]; then break; fi
  done
  if app_colgada "al terminar"; then fallos=1; fi
  [ "$fallos" -ne 0 ] || anotar "RESULTADO: todos los guiones correctos"
  return "$fallos"
}

# sin-cambios: compara con el último antecesor que CircleCI dio por bueno, no con el commit anterior: si ese
# está en rojo, un cambio de la web no lo puede poner en verde. Si algo no se puede saber, se prueba la app.
sin_cambios() {
  local proyecto=${CIRCLE_PROJECT_USERNAME:-kalt2212}/${CIRCLE_PROJECT_REPONAME:-shareon} verdes sha cabeza archivos
  cabeza=$(git rev-parse HEAD) || return 1
  verdes=$(set -o pipefail; curl -fsS --retry 2 --max-time 30 "https://circleci.com/api/v1.1/project/github/$proyecto?limit=100&filter=successful&shallow=true" |
    jq -r '.[] | select(.workflows.job_name == "qa-android" and .outcome == "success") | .vcs_revision') ||
    { echo "No se pueden leer las ejecuciones anteriores: se prueba la app"; return 1; }
  if grep -qxF "$cabeza" <<<"$verdes"; then echo "Este commit ya pasó y se ha repetido a mano: se prueba"; return 1; fi
  for sha in $verdes; do
    git merge-base --is-ancestor "$sha" HEAD 2>/dev/null || continue
    archivos=$(git diff --name-only --no-renames "$sha" HEAD) || continue
    if ! grep -qvE '^(web|docs)/|[.]md$|^scripts/(test_)?play_release[.]py$|^$' <<<"$archivos"; then
      echo "Misma app que en $sha, que pasó las pruebas: no se repiten"
      return 0
    fi
  done
  echo "La app o sus pruebas han cambiado desde la última ejecución en verde: se prueba"
  return 1
}

orden=${1:-}
[ $# -eq 0 ] || shift
case $orden in
  sin-cambios) sin_cambios;;
  listo) listo "${1:?faltan los segundos}";;
  flujos) [ $# -gt 0 ] || exit 2; flujos "$@";;
  *) echo "Uso: ci.sh <sin-cambios|listo|flujos>" >&2; exit 2;;
esac
