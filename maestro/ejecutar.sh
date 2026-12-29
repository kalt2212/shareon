#!/bin/bash
# ejecutar.sh <guion> <etiqueta>: pasa un guion en el dispositivo fijado por serial.
# En descargar usa un nombre nuevo en cada ejecución y coteja la copia con el PNG de origen (SHA-256).
# En seleccion prepara los archivos del servidor y comprueba qué queda en él y en el dispositivo.
# En horizontal mide los botones con la barra de tres botones a un lado.
# Nunca borra archivos del dispositivo. Variables y códigos de salida: README.md.
set -u

uso() {
  echo "Error: $1" >&2
  echo "Uso: ejecutar.sh <preparar|abrir|descargar|seleccion|region-s3|horizontal> <etiqueta>" >&2
  echo "La etiqueta y la variable SUFIJO solo admiten letras sin tilde, números y guiones." >&2
  exit 2
}
nombre_valido() ( LC_ALL=C; case $1 in ''|*[!A-Za-z0-9-]*) exit 1;; esac )

[ $# -eq 2 ] || uso "hacen falta dos argumentos"
FLUJO=$1; ETIQUETA=$2; SUFIJO=${SUFIJO:-$(date +%Y%m%d-%H%M%S)-$$}
case $FLUJO in preparar|abrir|descargar|seleccion|region-s3|horizontal) ;; *) uso "flujo no válido";; esac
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
export MAESTRO_CLI_NO_ANALYTICS=1 MAESTRO_DISABLE_UPDATE_CHECK=true MAESTRO_CLI_ANALYSIS_NOTIFICATION_DISABLED=true
ADB=${ADB:-$ANDROID_HOME/platform-tools/adb}
MAESTRO=${MAESTRO:-maestro}

mkdir -p "$REGISTROS" || exit 3
NOMBRE=$ETIQUETA-$SUFIJO-$FLUJO
REGISTRO=$REGISTROS/$NOMBRE.txt
SECONDS=0

# terminar <código> <mensaje>: apunta el resultado y sale.
terminar() {
  [ -z "${PASARELA:-}" ] || kill "$PASARELA" 2>/dev/null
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

# en_dispositivo <orden>: como adb shell, sin leer la entrada y con los errores en el registro.
en_dispositivo() { "$ADB" -s "$SERIAL" shell "$1" </dev/null 2>>"$REGISTRO"; }
# huellas <carpeta>: "huella nombre" de cada archivo, por orden de nombre. No entra en subcarpetas.
huellas() ( cd "$1" && for f in *; do [ -f "$f" ] || continue; h=$(shasum -a 256 <"$f") || exit 1; echo "${h%% *} $f"; done )

CONN=QA-ADR41
DATOS=(-e "DAV_URL=${DAV_URL:-http://10.0.2.2:8088}" -e "FILE=$FILE" -e "SAVE_AS=$COPIA")
case $FLUJO in
  seleccion)
    CONN=QA-ADR121
    LOTE=${LOTE:-$REGISTROS/dav-lote}
    CARPETA=lote-$ETIQUETA-$SUFIJO
    mkdir -p "$LOTE" || terminar 3 "no se puede crear $LOTE"
    mkdir -p "$LOTE/carpeta-lote" && echo "Archivo ficticio de $CARPETA" >"$LOTE/carpeta-lote/dentro.txt" ||
      terminar 3 "no se puede preparar la carpeta de $LOTE"
    for f in a b c; do echo "Archivo ficticio $f de $CARPETA" >"$LOTE/lote-$f.txt"; done
    # A 500 KB/s dan dos minutos para pulsar Cancelar: Maestro tarda mientras la barra de progreso se mueve.
    for n in 1 2; do head -c 60000000 /dev/zero >"$LOTE/grande-$n.bin"; done
    ANTES=$(huellas "$LOTE") || terminar 3 "no se pueden preparar los archivos de $LOTE"
    en_dispositivo "mkdir /sdcard/Download/$CARPETA" || terminar 4 "no se puede crear la carpeta $CARPETA en $SERIAL"
    # La app entra por una pasarela que retiene el borrado de carpeta-lote hasta que el guion lo pide.
    PASO=${LOTE_PASO:-8091}
    python3 "$AQUI/borrado-lento.py" "$PASO" "${LOTE_PUERTO:-8089}" carpeta-lote >>"$REGISTRO" 2>&1 </dev/null &
    PASARELA=$!
    disown "$PASARELA"
    curl -fsS --retry 10 --retry-delay 1 --retry-connrefused -o /dev/null "http://127.0.0.1:$PASO/lote-c.txt" 2>>"$REGISTRO" ||
      terminar 3 "no responde el WebDAV del lote a través de la pasarela del puerto $PASO"
    DATOS=(-e "DAV_URL=http://10.0.2.2:$PASO" -e "SEGUIR_URL=http://127.0.0.1:$PASO/seguir" -e "CARPETA=$CARPETA")
    ;;
  region-s3)
    # Al repetirlo, otro nombre: la conexión del primer intento puede haberse guardado ya.
    CONN=QA-ADR120; [ "${INTENTO:-1}" = 1 ] || CONN=$CONN-$INTENTO
    [ -n "${S3_CLAVE:-}" ] && [ -n "${S3_SECRETO:-}" ] || terminar 3 "faltan S3_CLAVE y S3_SECRETO, las claves ficticias del servidor S3"
    DATOS=(-e "S3_SERVIDOR=${S3_SERVIDOR:-10.0.2.2:8090}" -e "S3_BUCKET=${S3_BUCKET:-qa-bucket}" -e "S3_ARCHIVO=${S3_ARCHIVO:-archivo-ficticio.txt}"
      -e "S3_REGION=${S3_REGION:-eu-west-1}" -e "S3_REGION_MALA=${S3_REGION_MALA:-us-east-1}" -e "S3_CLAVE=$S3_CLAVE" -e "S3_SECRETO=$S3_SECRETO")
    ;;
  horizontal)
    en_dispositivo "cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.threebutton" ||
      terminar 4 "no se puede poner la barra de tres botones en $SERIAL"
    ;;
esac

# Si un guion anterior falló con el selector de archivos abierto, taparía la app.
for app in com.google.android.documentsui com.android.documentsui; do en_dispositivo "am force-stop $app"; done
"$MAESTRO" --device "$SERIAL" test --no-ansi --test-output-dir "$REGISTROS/$NOMBRE" \
  -e "APP_ID=${APP_ID:-app.shareon.qa}" -e "CONN=$CONN" "${DATOS[@]}" "$AQUI/$FLUJO.yaml" >>"$REGISTRO" 2>&1
rc=$?
[ $rc -eq 0 ] || terminar 6 "Maestro ha fallado (código $rc)"

if [ "$FLUJO" = seleccion ]; then
  # Se descargaron y borraron lote-a y lote-b; la descarga cancelada no deja nada. Lo demás sigue igual en el servidor,
  # menos carpeta-lote, que se borró entera.
  [ ! -e "$LOTE/carpeta-lote" ] || terminar 9 "carpeta-lote sigue en el servidor"
  # Una carpeta vacía no es un fallo del dispositivo: la app no guardó nada, y eso lo dice la comparación (9).
  BAJADOS=$(en_dispositivo "cd /sdcard/Download/$CARPETA || exit 1; sha256sum * 2>/dev/null; true") || terminar 4 "no se puede leer $CARPETA en $SERIAL"
  BAJADOS=$(printf '%s\n' "$BAJADOS" | tr -d '\r' | tr -s ' ')
  QUEDAN=$(huellas "$LOTE") || terminar 3 "no se puede leer $LOTE"
  printf 'En el dispositivo:\n%s\nEn el servidor:\n%s\n' "$BAJADOS" "$QUEDAN" | tee -a "$REGISTRO"
  [ "$BAJADOS" = "$(grep -E ' lote-[ab]\.txt$' <<<"$ANTES")" ] || terminar 9 "los archivos descargados no son los esperados"
  [ "$QUEDAN" = "$(grep -vE ' lote-[ab]\.txt$' <<<"$ANTES")" ] || terminar 9 "en el servidor no queda lo esperado"
  terminar 0 "descargados y borrados solo los marcados"
fi

if [ "$FLUJO" = horizontal ]; then
  en_dispositivo "uiautomator dump /data/local/tmp/adr113.xml >&2 && cat /data/local/tmp/adr113.xml" >"$REGISTROS/$NOMBRE.xml" ||
    terminar 4 "no se pueden leer los botones de la pantalla de $SERIAL"
  en_dispositivo "dumpsys window windows" >"$REGISTROS/$NOMBRE-ventanas.txt" || terminar 4 "no se puede leer la barra de $SERIAL"
  python3 "$AQUI/barras.py" "$REGISTROS/$NOMBRE.xml" "$REGISTROS/$NOMBRE-ventanas.txt" 2>&1 | tee -a "$REGISTRO"
  [ "${PIPESTATUS[0]}" -eq 0 ] || terminar 9 "hay botones tapados, o no se pudieron medir"
  en_dispositivo "settings put system user_rotation 0" || terminar 4 "no se puede volver a vertical en $SERIAL"
  terminar 0 "ningún botón bajo la barra de navegación"
fi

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
