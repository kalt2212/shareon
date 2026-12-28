#!/usr/bin/env bash
# Prueba: gitleaks debe ver un secreto que solo añade un commit de merge.
# Sin -m, "git log -p" no muestra el diff de los merges y gitleaks no lo ve.
# Crea un repositorio desechable con un merge "malvado" que añade un token falso generado al
# vuelo (el literal no está en este fichero) y ejecuta gitleaks con las --log-opts que usa
# secrets-scan.yml, leídas del propio workflow.
# Uso: bash .github/ci/tests/test-gitleaks-merge.sh <ruta a gitleaks>
set -uo pipefail

gitleaks=$(cd "$(dirname "${1:?ruta a gitleaks}")" && pwd)/$(basename "$1")
here=$(cd "$(dirname "$0")" && pwd)
wf="$here/../../workflows/secrets-scan.yml"
config="$here/../gitleaks.toml"
log_opts=$(sed -n 's/^ *GITLEAKS_LOG_OPTS: *"\(.*\)"$/\1/p' "$wf")
if [[ -z "$log_opts" ]]; then echo "FAIL no se encontró GITLEAKS_LOG_OPTS en $wf"; exit 1; fi
fails=0; n=0

repo=$(mktemp -d)
trap 'rm -rf "$repo"' EXIT
export GIT_AUTHOR_NAME=test GIT_AUTHOR_EMAIL=test@example.invalid
export GIT_COMMITTER_NAME=test GIT_COMMITTER_EMAIL=test@example.invalid
g() { git -C "$repo" -c init.defaultBranch=main -c commit.gpgsign=false "$@" >/dev/null 2>&1; }
g init
echo base > "$repo/Base.kt"; g add -A; g commit -m base
g checkout -b side; echo side > "$repo/Side.kt"; g add -A; g commit -m side
g checkout main; echo main > "$repo/Main.kt"; g add -A; g commit -m main
g merge --no-ff --no-commit side
token="ghp_$(LC_ALL=C tr -dc 'A-Za-z0-9' < /dev/urandom | head -c 36)"
printf 'val token = "%s"\n' "$token" > "$repo/Secret.kt"
g add -A; g commit -m "merge side"
if [[ $(git -C "$repo" rev-list --merges --count HEAD) != 1 ]]; then echo "FAIL no se creó el merge"; exit 1; fi

# check <esperado: leak|clean> <descripción> <opciones de gitleaks...>
check() {
  local want=$1 what=$2 got; shift 2
  n=$((n + 1))
  (cd "$repo" && "$gitleaks" git --config "$config" --no-banner --redact "$@" . >/dev/null 2>&1)
  case $? in 0) got=clean ;; 1) got=leak ;; *) got=error ;; esac
  if [[ "$got" == "$want" ]]; then echo "ok   $want  $what"
  else echo "FAIL $what: esperado $want, obtenido $got"; fails=$((fails + 1)); fi
}

check leak  "secreto en un merge, con --log-opts=\"$log_opts\"" --log-opts="$log_opts"
# Control: con las opciones por defecto de gitleaks el merge no se ve. Si esta prueba falla
# tras subir gitleaks, la versión nueva ya escanea los merges por sí sola.
check clean "control: mismo historial con las opciones por defecto"

echo "$((n - fails))/$n pruebas correctas"
[[ $fails -eq 0 ]]
