#!/usr/bin/env bash
# Decide si una PR que toca la configuración de los escáneres tiene una
# aprobación vigente de un mantenedor para el SHA exacto de su cabeza.
#
# La aprobación es un commit status de GitHub con contexto
# security-config-approval sobre el SHA de head, en estado success, creado por
# una identidad de APPROVERS. GitHub lo ata a ese SHA: un commit nuevo no lo
# hereda. Revocar = publicar un status failure o error con el mismo contexto
# (cuenta el más reciente). La protección es la comprobación del autor: un
# workflow de la PR puede pedir statuses: write y crear el status, pero queda a
# nombre de github-actions[bot], que no está en APPROVERS. No relajar esa
# comprobación.
#
# Deniega por defecto: datos ausentes o ilegibles, cabeza distinta, status
# ausente, revocado, pendiente o de una identidad no autorizada.
#
# Entorno:
#   EVENT_HEAD_SHA    SHA de head del evento que lanzó el guardián
#   CURRENT_HEAD_SHA  SHA de head actual de la PR (API de pulls)
#   STATUSES_FILE     JSON de GET /repos/{o}/{r}/commits/{EVENT_HEAD_SHA}/statuses
#   APPROVERS         logins autorizados, separados por espacios
# Salida: 0 aprobada; 1 denegada. Motivo en stdout.
set -uo pipefail

context=security-config-approval
deny() { echo "DENEGADA: $*"; exit 1; }

sha_re='^[0-9a-f]{40}$'
[[ "${EVENT_HEAD_SHA:-}" =~ $sha_re ]] || deny "falta el SHA de head del evento"
[[ "${CURRENT_HEAD_SHA:-}" =~ $sha_re ]] || deny "falta el SHA de head actual de la PR"
[[ "$EVENT_HEAD_SHA" == "$CURRENT_HEAD_SHA" ]] || deny "la cabeza de la PR ($CURRENT_HEAD_SHA) no es la evaluada ($EVENT_HEAD_SHA)"
[[ -n "${APPROVERS// /}" ]] || deny "no hay identidades autorizadas"
[[ -r "${STATUSES_FILE:-}" ]] || deny "faltan los statuses del commit"
jq -e 'type == "array"' "$STATUSES_FILE" >/dev/null 2>&1 || deny "los statuses del commit no son legibles"

# Cada status del contexto debe tener created_at "AAAA-MM-DDTHH:MM:SSZ" (el
# formato de la API de GitHub) e id entero. Con ese formato fijo, comparar el
# texto es cronológico. Si alguno no lo cumple, no se puede saber cuál es el más
# reciente: se deniega.
jq -e --arg c "$context" \
  '[.[] | select(.context == $c)]
   | all((.created_at | type == "string" and test("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$"))
         and (.id | type == "number" and . == floor))' \
  "$STATUSES_FILE" >/dev/null 2>&1 || deny "un status $context tiene created_at o id ilegible"

# El más reciente del contexto: created_at y, si empatan, id.
latest=$(jq -c --arg c "$context" \
  '[.[] | select(.context == $c)] | sort_by(.created_at, .id) | last // empty' "$STATUSES_FILE")
[[ -n "$latest" ]] || deny "no hay aprobación $context para $EVENT_HEAD_SHA"

state=$(jq -r '.state // ""' <<<"$latest")
creator=$(jq -r '.creator.login // ""' <<<"$latest")
created=$(jq -r '.created_at // ""' <<<"$latest")
[[ "$state" == "success" ]] || deny "la aprobación más reciente está en estado '$state' (revocada o pendiente)"
[[ -n "$creator" ]] || deny "la aprobación no tiene autor"
authorized=false
for a in $APPROVERS; do [[ "$creator" == "$a" ]] && authorized=true; done
[[ "$authorized" == "true" ]] || deny "la aprobación la creó '$creator', que no está autorizado"

echo "APROBADA: $context de $creator ($created) para $EVENT_HEAD_SHA"
exit 0
