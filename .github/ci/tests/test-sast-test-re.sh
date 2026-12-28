#!/usr/bin/env bash
# Pruebas: qué rutas trata sast.yml como pruebas (sus ERROR de Semgrep se
# informan pero no bloquean). Lee la expresión del propio workflow. Necesita python3.
# Uso: bash .github/ci/tests/test-sast-test-re.sh
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
python3 - "$here/../../workflows/sast.yml" <<'PY'
import re, sys
src = open(sys.argv[1]).read()
m = re.search(r'test_re = re\.compile\(r"(.*)"\)', src)
if not m:
    print("FAIL no se encontró test_re"); sys.exit(1)
test_re = re.compile(m.group(1))
cases = [
    ("test", "core/src/test/kotlin/app/shareon/core/TlsFixtures.kt"),
    ("test", "app/src/test/java/app/shareon/X.kt"),
    ("test", "app/src/androidTest/java/app/shareon/X.kt"),
    ("test", "app/src/testDebug/kotlin/X.kt"),
    # Se publican: deben bloquear.
    ("ship", "app/src/main/java/src/test/Evil.kt"),
    ("ship", "app/src/main/kotlin/src/androidTestX/Y.kt"),
    ("ship", "app/src/main/java/app/shareon/test/X.kt"),
    ("ship", "core/src/main/kotlin/app/shareon/core/SftpSession.kt"),
    ("ship", "other/src/test/X.kt"),
    ("ship", "x/app/src/test/X.kt"),
]
fails = 0
for want, path in cases:
    got = "test" if test_re.match(path) else "ship"
    if got == want: print(f"ok   {want}  {path}")
    else: print(f"FAIL {path}: esperado {want}, obtenido {got}"); fails += 1
print(f"{len(cases) - fails}/{len(cases)} pruebas correctas")
sys.exit(1 if fails else 0)
PY
