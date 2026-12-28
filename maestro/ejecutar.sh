#!/bin/bash
# ejecutar.sh <preparar|abrir|descargar> <etiqueta>: pasa un guion en el dispositivo fijado por serial.
# En descargar usa un nombre nuevo en cada ejecución y coteja la copia con el PNG de origen (SHA-256).
# Nunca borra nada del dispositivo. Variables y códigos de salida: README.md.
set -u

uso() {
  echo "Error: $1" >&2
  echo "Uso: ejecutar.sh <preparar|abrir|descargar> <etiqueta>" >&2
  echo "La etiqueta y la variable SUFIJO solo admiten letras sin tilde, números y guiones." >&2
  exit 2
}
nombre_valido() ( LC_ALL=C; case $1 in ''|*[!A-Za-z0-9-]*) exit 1;; esac )

[ $# -eq 2 ] || uso "hacen falta dos argumentos"
FLUJO=$1; ETIQUETA=$2; SUFIJO=${SUFIJO:-$(date +%Y%m%d-%H%M%S)-$$}
case $FLUJO in preparar|abrir|descargar) ;; *) uso "flujo no válido";; esac
nombre_valido "$ETIQUETA" || uso "etiqueta no válida"
nombre_valido "$SUFIJO" || uso "SUFIJO no válido"

AQUI=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd) || exit 3
REGISTROS=$(dirname "$AQUI")/build/maestro
SERIAL=${SERIAL:-emulator-5554}
FILE=imagen-ficticia-adr67.png
PNG_ORIGEN=${PNG_ORIGEN:-$REGISTROS/dav/$FILE}
COPIA=copia-adr67-$ETIQUETA-$SUFIJO.png
export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}
export ANDROID_HOME=${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}
export PATH=$ANDROID_HOME/platform-tools:$JAVA_HOME/bin:$PATH
export MAESTRO_CLI_NO_ANALYTICS=1 MAESTRO_CLI_ANALYSIS_NOTIFICATION_DISABLED=true
ADB=${ADB:-$ANDROID_HOME/platform-tools/adb}
MAESTRO=${MAESTRO:-maestro}

mkdir -p "$REGISTROS" || exit 3
NOMBRE=$ETIQUETA-$SUFIJO-$FLUJO
REGISTRO=$REGISTROS/$NOMBRE.txt
SECONDS=0

# terminar <código> <mensaje>: apunta el resultado y sale.
terminar() {
  echo "$(date +%H:%M:%S) $NOMBRE rc=$1 ${SECONDS}s $2" | tee -a "$REGISTROS/tiempos.txt" "$REGISTRO"
  [ "$1" -eq 0 ] || echo "Registro: $REGISTRO" >&2
  exit "$1"
}

# buscar <acción de find>: deja en RESULTADO lo que find da para el nombre exacto de esta ejecución.
# Solo vale si la respuesta acaba en FIN:0. Sin esa marca (adb caído, respuesta cortada, find con
# errores) devuelve 1, para que un fallo nunca se lea como "no existe".
# "/sdcard/." sigue el enlace simbólico. Android/data y Android/obb se saltan: son privadas de cada
# app y el selector de archivos no guarda ahí.
buscar() {
  local salida
  salida=$("$ADB" -s "$SERIAL" shell "find /sdcard/. \( -path /sdcard/./Android/data -o -path /sdcard/./Android/obb \) -prune -o -name $COPIA $1; echo FIN:\$?" </dev/null 2>>"$REGISTRO") || return 1
  salida=${salida//$'\r'/}
  case $salida in
    FIN:0) RESULTADO='';;
    *$'\n'FIN:0) RESULTADO=${salida%$'\n'FIN:0};;
    *) printf '%s\n' "$salida" >>"$REGISTRO"; return 1;;
  esac
}

[ -f "$PNG_ORIGEN" ] && [ -s "$PNG_ORIGEN" ] || terminar 3 "el PNG de origen no es un archivo con contenido: $PNG_ORIGEN"
ORIGEN=$(shasum -a 256 <"$PNG_ORIGEN") || terminar 3 "no se puede leer el PNG de origen: $PNG_ORIGEN"
ORIGEN=${ORIGEN%% *}
command -v "$MAESTRO" >/dev/null || terminar 3 "no se encuentra maestro: $MAESTRO"

if [ "$FLUJO" = descargar ]; then
  command -v "$ADB" >/dev/null || terminar 3 "no se encuentra adb: $ADB"
  buscar -print || terminar 4 "no se puede comprobar en $SERIAL si ya existe $COPIA"
  [ -z "$RESULTADO" ] || terminar 5 "ya existe $COPIA en $SERIAL; usa otro SUFIJO"
fi

"$MAESTRO" --device "$SERIAL" test --no-ansi --test-output-dir "$REGISTROS/$NOMBRE" \
  -e "APP_ID=${APP_ID:-app.shareon.qa}" -e CONN=QA-ADR41 -e "DAV_URL=${DAV_URL:-http://10.0.2.2:8088}" \
  -e "FILE=$FILE" -e "SAVE_AS=$COPIA" "$AQUI/$FLUJO.yaml" >>"$REGISTRO" 2>&1
rc=$?
[ $rc -eq 0 ] || terminar 6 "Maestro ha fallado (código $rc)"
[ "$FLUJO" = descargar ] || terminar 0 "correcto"

buscar -print || terminar 4 "no se puede comprobar en $SERIAL la copia $COPIA"
case $RESULTADO in
  '') terminar 9 "falta la copia $COPIA";;
  *$'\n'*) terminar 9 "hay más de una copia $COPIA";;
esac
buscar '-exec sha256sum {} \;' || terminar 4 "no se puede calcular la huella de $COPIA"
HUELLA=${RESULTADO%% *}
case $HUELLA in
  '') terminar 9 "huella vacía de $COPIA";;
  e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855) terminar 9 "la copia $COPIA está vacía";;
  "$ORIGEN") terminar 0 "huella=igual $COPIA";;
  *) terminar 9 "huella DISTINTA ($HUELLA) de $COPIA; origen $ORIGEN";;
esac
