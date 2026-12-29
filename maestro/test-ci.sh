#!/bin/bash
# Prueba ci.sh sin emulador: adb, ejecutar.sh, curl y circleci son dobles. Tarda unos segundos.
set -u
CI=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)/ci.sh
T=$(mktemp -d) || exit 1
trap 'rm -rf "$T"' EXIT
fallos=0
bien() { # <descripción> <código esperado> <código> <texto esperado> <salida>
  if [ "$2" = "$3" ] && grep -qF -- "$4" <<<"$5"; then echo "ok   $1"; else echo "MAL  $1 (código $3, se esperaba $2 y «$4»)"; echo "$5"; fallos=1; fi
}

mkdir "$T/bin"
# El estado del emulador falso son archivos de $E: aviso (ventana), logcat, sin-adb y ocupado.
cat >"$T/bin/adb" <<'A'
#!/bin/bash
shift 2
case "$*" in
  get-state) [ -e "$E/sin-adb" ] && exit 1; echo device;;
  "logcat -d -s"*) grep TestRunner "$E/logcat" 2>/dev/null;;
  "logcat -d"*) cat "$E/logcat" 2>/dev/null;;
  "shell dumpsys window"*) [ -e "$E/aviso" ] && echo "  Window #3 Window{1a2b u0 $(cat "$E/aviso")}:";;
  "shell "*"uiautomator dump"*) [ -e "$E/volcado-falla" ] && [[ $* == *"rm -f /data/local/tmp/aviso.xml;"* ]] && exit 1
    echo '<node resource-id="android:id/aerr_close" bounds="[70,1175][1010,1301]" /><node resource-id="android:id/aerr_wait" class="x" bounds="[70,1301][1010,1427]" />';;
  "shell am force-stop"*) rm -f "$E/aviso";;
  "shell settings put"*) [ -e "$E/cuelgue" ] && echo 'Application Not Responding: app.shareon' >"$E/aviso";;
  "shell input tap"*) echo "$*" >>"$E/toques"; rm -f "$E/aviso";;
  "shell cat /proc/stat") n=$(($(cat "$E/n" 2>/dev/null || echo 0) + 1)); echo "$n" >"$E/n"
    if [ -e "$E/ocupado" ]; then echo "cpu  $((n * 100)) 0 0 5 0 0 0 0 0 0"; else echo "cpu  5 0 0 $((n * 100)) 0 0 0 0 0 0"; fi;;
esac
exit 0
A
# Cada guion hace lo que diga $E/<guion>-<intento>; sin ese archivo, pasa.
cat >"$T/ejecutar" <<'A'
echo "$1-$INTENTO" >>"$E/pasados"
r=$REGISTROS/ci-$SUFIJO-$1
printf 'Running on qa\n > Flow %s\n' "$1" >"$r.txt"
[ -e "$E/$1-$INTENTO" ] || exit 0
. "$E/$1-$INTENTO"
A
chmod +x "$T/bin/adb"
export PATH="$T/bin:$PATH" ADB="$T/bin/adb" EJECUTAR="$T/ejecutar" PAUSA=0 APP_ID=app.shareon E REGISTROS
nuevo() { E=$(mktemp -d "$T/e.XXXX"); REGISTROS=$E/r; mkdir "$REGISTROS"; }
paso='echo "Tap on \"Add connection\"... FAILED" >>"$r.txt"; exit 6'
prueba() { salida=$(bash "$CI" "$@" 2>&1); rc=$?; }

nuevo; prueba flujos preparar abrir
bien "todo correcto" 0 $rc "todos los guiones correctos" "$salida"

SYSUI='Application Not Responding: com.android.systemui'
nuevo; echo "echo '$SYSUI' >\$E/aviso; $paso" >"$E/preparar-1"; prueba flujos preparar abrir
bien "System UI tapa la app: se cierra y se repite" 0 $rc "CAUSA preparar (intento 1): EMULADOR: aviso del sistema" "$salida"
bien "  pulsa Esperar" 0 0 "input tap 540 1364" "$(cat "$E/toques")"
bien "  un solo reintento y sigue" 0 0 "preparar-1 preparar-2 abrir-1" "$(tr '\n' ' ' <"$E/pasados")"

nuevo; for i in 1 2; do echo "echo '$SYSUI' >\$E/aviso; $paso" >"$E/preparar-$i"; done; prueba flujos preparar abrir
bien "el emulador falla dos veces: rojo" 1 $rc "RESULTADO preparar: FALLO, por EMULADOR" "$salida"
bien "  no hay tercer intento" 0 0 "preparar-1 preparar-2 ." "$(tr '\n' ' ' <"$E/pasados")."

nuevo; echo "echo '$SYSUI' >\$E/aviso; $paso" >"$E/abrir-1"; echo "$paso" >"$E/abrir-2"; prueba flujos abrir
bien "tras el emulador falla la app: rojo" 1 $rc "RESULTADO abrir: FALLO, por APP" "$salida"

nuevo; echo "$paso" >"$E/abrir-1"; prueba flujos abrir descargar
bien "fallo de la app: rojo" 1 $rc "CAUSA abrir (intento 1): APP" "$salida"
bien "  sin repetir, y los demás se pasan" 0 0 "abrir-1 descargar-1 ." "$(tr '\n' ' ' <"$E/pasados")."

nuevo; echo "exit 9" >"$E/descargar-1"; prueba flujos descargar
bien "huella distinta: rojo sin repetir" 1 $rc "APP: el resultado no es el esperado (código 9)" "$salida"

nuevo; echo "echo 'Application Not Responding: app.shareon' >\$E/aviso; $paso" >"$E/abrir-1"; prueba flujos abrir descargar
bien "la app no responde: rojo" 1 $rc "APP: Application Not Responding: app.shareon" "$salida"
bien "  el guion siguiente se pasa igual" 0 0 "abrir-1 descargar-1 ." "$(tr '\n' ' ' <"$E/pasados")."

nuevo; echo "echo '$SYSUI' >\$E/aviso; echo 'E AndroidRuntime: Process: app.shareon, PID: 7' >\$E/logcat; $paso" >"$E/abrir-1"; prueba flujos abrir
bien "la app se cierra, aunque haya aviso del sistema: rojo" 1 $rc "APP: se cerró" "$salida"

nuevo; echo "touch \$E/cuelgue; echo '$SYSUI' >\$E/aviso; $paso" >"$E/abrir-1"; ESPERA=1 prueba flujos abrir descargar
bien "la app se cuelga antes del reintento: rojo" 1 $rc "CAUSA abrir: APP: Application Not Responding: app.shareon" "$salida"
bien "  no se repite, y los demás se pasan" 0 0 "abrir-1 descargar-1 ." "$(tr '\n' ' ' <"$E/pasados")."

nuevo; echo "echo 'Application Not Responding: app.shareon' >\$E/aviso" >"$E/horizontal-1"; prueba flujos horizontal
bien "la app se cuelga al terminar: rojo" 1 $rc "RESULTADO al terminar: FALLO, por APP" "$salida"

nuevo; echo "echo 'E TestRunner: Caused by: java.net.BindException: Address already in use' >\$E/logcat; exit 6" >"$E/horizontal-1"; prueba flujos horizontal
bien "puerto de Maestro ocupado: se repite" 0 $rc "EMULADOR: el controlador de Maestro no arrancó: java.net.BindException" "$salida"

nuevo; echo "mkdir -p \$r; echo '{\"text\" : \"System UI isn'\"'\"'t responding\"}' >\$r/step-006-x.json; $paso" >"$E/abrir-1"; prueba flujos abrir
bien "aviso solo en la pantalla guardada: se repite" 0 $rc "EMULADOR: aviso del sistema en pantalla: \"System UI" "$salida"

# seleccion con el ejecutar.sh de verdad: /sdcard/Download es $E/sd y Maestro deja lo que diga $E/guardar.
mkdir "$T/bin2"
cat >"$T/bin2/adb" <<'A'
#!/bin/bash
case "$4" in
  *sdcard/Download*)
    echo "$4" >>"$E/ordenes"
    if [ -e "$E/adb-falla" ] && [[ $4 == *sha256sum* ]]; then exit 1; fi
    command -v sha256sum >/dev/null || { sha256sum() { shasum -a 256 "$@"; }; export -f sha256sum; }
    exec bash -c "${4//\/sdcard\/Download/$E/sd}";;
esac
exec "$T/bin/adb" "$@"
A
cat >"$T/bin2/maestro" <<'A'
#!/bin/bash
echo x >>"$E/pasadas"
cd "$LOTE" || exit 1
for f in $(cat "$E/guardar"); do cp "$f" "$E"/sd/lote-ci-*/; done
[ -e "$E/sin-carpeta" ] && rm -r "$E"/sd/lote-ci-*
rm -r carpeta-lote lote-a.txt lote-b.txt
A
printf '#!/bin/bash\nexit 0\n' | tee "$T/bin2/python3" >"$T/bin2/curl"
printf '#!/bin/bash\n[ "$1" = -c ] && set -- -c 10 "$3"\nexec /usr/bin/head "$@"\n' >"$T/bin2/head"
chmod +x "$T/bin2/"*
seleccion() { # <archivos que guarda la app>
  # Una copia: ejecutar.sh deja sus registros junto a él, y los de esta prueba no deben mezclarse con los reales.
  mkdir "$E/maestro" && cp "$(dirname "$CI")/ejecutar.sh" "$E/maestro/"; REGISTROS=$E/build/maestro
  mkdir "$E/sd"; echo "$1" >"$E/guardar"; echo png >"$E/png"
  salida=$(export T LOTE="$E/lote" PNG_ORIGEN="$E/png" MAESTRO="$T/bin2/maestro" ADB="$T/bin2/adb" PATH="$T/bin2:$PATH"
    EJECUTAR=$E/maestro/ejecutar.sh ESPERA=1 bash "$CI" flujos seleccion 2>&1); rc=$?
  pasadas=$(grep -c x "$E/pasadas")
}
nuevo; seleccion "lote-a.txt lote-b.txt"
bien "seleccion guarda los dos: correcto" 0 $rc "descargados y borrados solo los marcados" "$salida"
nuevo; seleccion ""
bien "seleccion no guarda nada: rojo, por la app" 1 $rc "CAUSA seleccion (intento 1): APP: el resultado no es el esperado (código 9)" "$salida"
bien "  sin repetir" 0 0 "=1=" "=$pasadas="
nuevo; seleccion "lote-a.txt"
bien "seleccion guarda solo uno: rojo, por la app" 1 $rc "APP: el resultado no es el esperado (código 9)" "$salida"
nuevo; touch "$E/adb-falla"; seleccion "lote-a.txt lote-b.txt"
bien "adb falla al leer lo guardado: sigue siendo del emulador" 1 $rc "CAUSA seleccion (intento 1): EMULADOR: no respondió" "$salida"
nuevo; touch "$E/sin-carpeta"; seleccion ""
bien "no se puede entrar en la carpeta: código 4" 1 $rc "rc=4" "$salida"

nuevo; prueba listo 20
bien "emulador desocupado" 0 $rc "Emulador listo" "$salida"
nuevo; echo "$SYSUI" >"$E/aviso"; prueba listo 20
bien "cierra el aviso y espera" 0 $rc "se cierra: $SYSUI" "$salida"
nuevo; echo "$SYSUI" >"$E/aviso"; touch "$E/volcado-falla"; prueba listo 1
bien "si falla el volcado, no pulsa con el anterior" 0 0 "nada" "$(cat "$E/toques" 2>/dev/null || echo nada)"
nuevo; touch "$E/ocupado"; PAUSA=1 prueba listo 2
bien "emulador ocupado: avisa y sigue" 0 $rc "sigue ocupado" "$salida"

# sin-cambios, en un repositorio de usar y tirar.
cat >"$T/bin/curl" <<'A'
#!/bin/bash
[ -e "$E/sin-red" ] && exit 22
sed 's/.*/{"workflows":{"job_name":"qa-android"},"outcome":"success","vcs_revision":"&"}/' "$E/verdes" | jq -s .
A
chmod +x "$T/bin/curl"
export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1 GIT_AUTHOR_NAME=qa GIT_AUTHOR_EMAIL=qa@example.invalid GIT_COMMITTER_NAME=qa GIT_COMMITTER_EMAIL=qa@example.invalid
git init -q "$T/repo" && cd "$T/repo" || exit 1
confirmar() { for f in "$@"; do mkdir -p "$(dirname "$f")"; echo "$RANDOM$RANDOM" >>"$f"; done; git add -A; git commit -qm x; git rev-parse HEAD; }
base=$(confirmar app/a.kt web/a docs/a scripts/play_release.py)
nuevo; echo "$base" >"$E/verdes"
prueba sin-cambios; bien "repetir el mismo commit sí prueba" 1 $rc "repetido a mano" "$salida"
web=$(confirmar web/a docs/b.txt README.md core/LEEME.md scripts/play_release.py scripts/test_play_release.py)
prueba sin-cambios; bien "solo web, docs, .md y publicación: no prueba" 0 $rc "Misma app que en $base" "$salida"
printf '%s\n' "$web" "$base" >"$E/verdes"; prueba sin-cambios; bien "repetir un commit de web que ya pasó: prueba" 1 $rc "repetido a mano" "$salida"
echo "$base" >"$E/verdes"
touch "$E/sin-red"; prueba sin-cambios; bien "sin respuesta de CircleCI: prueba" 1 $rc "No se pueden leer" "$salida"; rm "$E/sin-red"
confirmar app/a.kt >/dev/null; prueba sin-cambios; bien "cambia la app: prueba" 1 $rc "se prueba" "$salida"
confirmar web/a >/dev/null; prueba sin-cambios; bien "web sobre un commit de la app sin verde: prueba" 1 $rc "se prueba" "$salida"
git checkout -q "$web"; git mv app/a.kt docs/a.kt; git commit -qm x
prueba sin-cambios; bien "mover un archivo de la app a docs: prueba" 1 $rc "se prueba" "$salida"
git checkout -q "$web"; confirmar scripts/otro.py >/dev/null
prueba sin-cambios; bien "otro guion: prueba" 1 $rc "se prueba" "$salida"
git checkout -q "$base"; otra=$(confirmar docs/z); git checkout -q "$web"; confirmar web/z >/dev/null; echo "$otra" >"$E/verdes"
prueba sin-cambios; bien "verde de otra rama: no cuenta" 1 $rc "se prueba" "$salida"

[ "$fallos" -eq 0 ] && echo "ci.sh: todo correcto"
exit "$fallos"
