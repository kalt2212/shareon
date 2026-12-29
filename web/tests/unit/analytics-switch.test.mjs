// Prueba el otro valor de ANALYTICS_ENABLED: copia web/ a una carpeta temporal, cambia el interruptor,
// genera public/ allí y ejecuta las mismas pruebas. Así el modo encendido sigue probado mientras la
// analítica está apagada (ADR-146), sin un segundo interruptor. Ejecutar: npm test
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { ANALYTICS_ENABLED } from "../../site.config.mjs";

const root = join(dirname(fileURLToPath(import.meta.url)), "..", "..");

test(`con ANALYTICS_ENABLED = ${!ANALYTICS_ENABLED}: build y pruebas de HTML, worker y formulario`, () => {
  const tmp = mkdtempSync(join(tmpdir(), "shareon-analytics-"));
  try {
    for (const d of ["content", "media", "scripts", "src", "tests", "package.json", "site.config.mjs", "wrangler.jsonc"]) {
      cpSync(join(root, d), join(tmp, d), { recursive: true });
    }
    const config = join(tmp, "site.config.mjs");
    const before = readFileSync(config, "utf8");
    const after = before.replace(/(export const ANALYTICS_ENABLED = )(?:true|false);/, `$1${!ANALYTICS_ENABLED};`);
    assert.notEqual(after, before, "interruptor no encontrado");
    writeFileSync(config, after);
    const env = { ...process.env };
    delete env.NODE_TEST_CONTEXT; // si no, el node --test anidado no ejecuta nada
    const run = (...args) => spawnSync(process.execPath, args, { cwd: tmp, env, encoding: "utf8" });
    const build = run("scripts/build.mjs");
    assert.equal(build.status, 0, build.stderr);
    const r = run("--test", "--test-reporter=tap", ...["static", "worker", "help"].map((n) => `tests/unit/${n}.test.mjs`));
    assert.equal(r.status, 0, r.stdout + r.stderr);
    assert.ok(Number(r.stdout.match(/^# pass (\d+)$/m)?.[1]) > 80, r.stdout);
  } finally {
    rmSync(tmp, { recursive: true, force: true });
  }
});
