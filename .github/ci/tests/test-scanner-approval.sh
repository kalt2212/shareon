#!/usr/bin/env bash
# Pruebas de .github/ci/scanner-approval.sh. Solo bash y jq.
# Uso: bash .github/ci/tests/test-scanner-approval.sh
set -uo pipefail

here=$(cd "$(dirname "$0")" && pwd)
script="$here/../scanner-approval.sh"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

A=1111111111111111111111111111111111111111
B=2222222222222222222222222222222222222222
fails=0; n=0

st() { # st <state> <creator> <created_at> <id> [context]
  printf '{"state":"%s","creator":{"login":"%s"},"created_at":"%s","id":%s,"context":"%s"}' \
    "$1" "$2" "$3" "$4" "${5:-security-config-approval}"
}

# check <nombre> <esperado 0|1> <event_sha> <current_sha> <approvers> <json|@none>
check() {
  local name=$1 want=$2 ev=$3 cur=$4 appr=$5 json=$6 file="$tmp/s.json" out rc
  n=$((n + 1))
  if [[ "$json" == "@none" ]]; then file="$tmp/missing.json"; else printf '%s' "$json" > "$file"; fi
  out=$(EVENT_HEAD_SHA="$ev" CURRENT_HEAD_SHA="$cur" STATUSES_FILE="$file" APPROVERS="$appr" bash "$script")
  rc=$?
  if [[ "$rc" == "$want" ]]; then echo "ok   $name -> $out"
  else echo "FAIL $name: esperado $want, obtenido $rc -> $out"; fails=$((fails + 1)); fi
}

ok="[$(st success kalt2212 2026-12-05T10:00:00Z 10)]"

check "aprobación vigente de un mantenedor para el SHA exacto"     0 $A $A kalt2212 "$ok"
check "cabeza distinta (commit nuevo tras evaluar)"        1 $A $B kalt2212 "$ok"
check "sin statuses"                                       1 $A $A kalt2212 "[]"
check "solo otros contextos (CI en verde no aprueba)"      1 $A $A kalt2212 "[$(st success kalt2212 2026-12-05T10:00:00Z 10 'security-gate')]"
check "revocada: failure posterior al success"             1 $A $A kalt2212 "[$(st failure kalt2212 2026-12-05T11:00:00Z 11),$(st success kalt2212 2026-12-05T10:00:00Z 10)]"
check "revocada aunque la API los devuelva desordenados"   1 $A $A kalt2212 "[$(st success kalt2212 2026-12-05T10:00:00Z 10),$(st error kalt2212 2026-12-05T11:00:00Z 11)]"
check "re-aprobada: success posterior al failure"          0 $A $A kalt2212 "[$(st success kalt2212 2026-12-05T12:00:00Z 12),$(st failure kalt2212 2026-12-05T11:00:00Z 11)]"
check "pendiente"                                          1 $A $A kalt2212 "[$(st pending kalt2212 2026-12-05T10:00:00Z 10)]"
check "identidad no autorizada"                            1 $A $A kalt2212 "[$(st success dependabot[bot] 2026-12-05T10:00:00Z 10)]"
check "bot de Actions no autorizado"                       1 $A $A kalt2212 "[$(st success github-actions[bot] 2026-12-05T10:00:00Z 10)]"
check "sin identidades autorizadas configuradas"           1 $A $A ""       "$ok"
check "fichero de statuses ausente"                        1 $A $A kalt2212 "@none"
check "JSON ilegible"                                      1 $A $A kalt2212 "no es json"
check "JSON que no es una lista"                           1 $A $A kalt2212 '{"message":"Not Found"}'
check "SHA de evento vacío"                                1 ""  $A kalt2212 "$ok"
check "SHA actual vacío"                                   1 $A ""  kalt2212 "$ok"
check "SHA abreviado"                                      1 1111111 1111111 kalt2212 "$ok"
check "aprobación sin autor"                               1 $A $A kalt2212 '[{"state":"success","created_at":"2026-12-05T10:00:00Z","id":1,"context":"security-config-approval"}]'

# Fechas ilegibles: una revocación con
# created_at ilegible tras un success válido no puede dejar ganar al success.
sv='{"state":"success","creator":{"login":"kalt2212"},"created_at":"2026-12-05T10:00:00Z","id":10,"context":"security-config-approval"}'
check "revocación sin created_at"                     1 $A $A kalt2212 "[$sv,"'{"state":"failure","creator":{"login":"kalt2212"},"id":11,"context":"security-config-approval"}]'
check "revocación con created_at null"                1 $A $A kalt2212 "[$sv,"'{"state":"failure","creator":{"login":"kalt2212"},"created_at":null,"id":11,"context":"security-config-approval"}]'
check "revocación con created_at no ISO"              1 $A $A kalt2212 "[$sv,"'{"state":"failure","creator":{"login":"kalt2212"},"created_at":"05/12/2026 11:00","id":11,"context":"security-config-approval"}]'
check "created_at con fracción tras success"          1 $A $A kalt2212 "[$sv,"'{"state":"failure","creator":{"login":"kalt2212"},"created_at":"2026-12-05T10:00:00.5Z","id":11,"context":"security-config-approval"}]'
check "id no numérico"                                     1 $A $A kalt2212 "[$sv,"'{"state":"failure","creator":{"login":"kalt2212"},"created_at":"2026-12-05T11:00:00Z","id":"11","context":"security-config-approval"}]'
check "created_at ilegible en otro contexto no afecta"     0 $A $A kalt2212 "[$sv,"'{"state":"failure","creator":{"login":"x"},"created_at":null,"id":12,"context":"security-gate"}]'

echo "$((n - fails))/$n pruebas correctas"
[[ $fails -eq 0 ]]
