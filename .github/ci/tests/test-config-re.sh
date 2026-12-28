#!/usr/bin/env bash
# Pruebas de config_re de scanner-config-guard.yml:
# qué rutas activan el guardián. Lee la expresión del propio workflow, así que prueba la que
# se ejecuta. Solo bash y sed.
# Uso: bash .github/ci/tests/test-config-re.sh
set -uo pipefail

here=$(cd "$(dirname "$0")" && pwd)
wf="$here/../../workflows/scanner-config-guard.yml"
config_re=$(sed -n "s/^ *config_re='\(.*\)'$/\1/p" "$wf")
if [[ -z "$config_re" ]]; then echo "FAIL no se encontró config_re en $wf"; exit 1; fi
fails=0; n=0

# check <esperado: guard|libre> <ruta>
check() {
  local want=$1 path=$2 got=libre
  n=$((n + 1))
  if [[ "$path" =~ $config_re ]]; then got=guard; fi
  if [[ "$got" == "$want" ]]; then echo "ok   $want  $path"
  else echo "FAIL $path: esperado $want, obtenido $got"; fails=$((fails + 1)); fi
}

# N-1: .gitattributes en cualquier nivel.
check guard .gitattributes
check guard app/.gitattributes
check guard core/src/main/.gitattributes
# N-2: cualquier workflow, también uno nuevo.
check guard .github/workflows/fake-security-gate.yml
check guard .github/workflows/nuevo.yaml
check guard .github/workflows/security-gate.yml
check guard .github/workflows/ci.yml
# Configuración de los escáneres y Dependabot.
check guard .github/ci/scanner-approval.sh
check guard .github/ci/tests/test-config-re.sh
check guard .github/ci/semgrepignore
check guard .github/ci/semgrep/mobsfscan.yml
check guard .github/dependabot.yml
check guard .gitleaks.toml
check guard .gitleaksignore
check guard app/.gitleaksignore
check guard app/gitleaks.toml/Keys.kt
check guard app/.semgrepignore
check guard osv-scanner.toml
check guard core/.osv-scanner.toml
# S-1: ficheros de build de Gradle (un sourceSet podría publicar desde src/test).
check guard app/build.gradle.kts
check guard core/build.gradle.kts
check guard build.gradle.kts
check guard settings.gradle.kts
check guard app/legacy.gradle
# Rutas normales: no activan el guardián.
check libre core/src/main/kotlin/app/shareon/core/SftpSession.kt
check libre gradle.properties
check libre docs/build.gradle.kts.md
check libre CONTRIBUTING.md
check libre .github/PULL_REQUEST_TEMPLATE.md
check libre docs/gitattributes.md
check libre app/.gitattributes.bak

echo "$((n - fails))/$n pruebas correctas"
[[ $fails -eq 0 ]]
