// Guardia de publicación del responsable (ADR-87): el build en modo publicación falla mientras
// CONTROLLER_NAME sea el marcador. Ejecutar: npm test.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { readFileSync, statSync } from "node:fs";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { buildMode, controllerProblems } from "../../scripts/publish-guard.mjs";
import { CONTROLLER_NAME, CONTROLLER_PLACEHOLDER } from "../../content/controller.mjs";

const root = join(dirname(fileURLToPath(import.meta.url)), "..", "..");

test("modo: publicación por defecto; borrador solo con WEB_BUILD_MODE=draft", () => {
  assert.equal(buildMode({}), "publish");
  assert.equal(buildMode({ WEB_BUILD_MODE: "publish" }), "publish");
  assert.equal(buildMode({ WEB_BUILD_MODE: "DRAFT" }), "publish");
  assert.equal(buildMode({ WEB_BUILD_MODE: "draft" }), "draft");
});

test("el marcador falla en publicación y pasa en borrador", () => {
  assert.equal(controllerProblems({ name: CONTROLLER_PLACEHOLDER, mode: "publish" }).length, 1);
  assert.match(controllerProblems({ name: CONTROLLER_PLACEHOLDER, mode: "publish" })[0], /marcador/);
  assert.deepEqual(controllerProblems({ name: CONTROLLER_PLACEHOLDER, mode: "draft" }), []);
  assert.deepEqual(controllerProblems({ name: "Nombre De Prueba", mode: "publish" }), []);
});

test("nombre vacío, con @ o con < > falla en cualquier modo", () => {
  for (const mode of ["publish", "draft"]) {
    for (const name of ["", "  ", "a@b.c", "<b>x</b>"]) assert.ok(controllerProblems({ name, mode }).length > 0, `${mode}: ${name}`);
  }
});

const placeholder = CONTROLLER_NAME.includes(CONTROLLER_PLACEHOLDER);
test("build en modo publicación con el marcador: sale con error sin tocar public/", { skip: placeholder ? false : "CONTROLLER_NAME ya está rellenado" }, () => {
  const before = statSync(join(root, "public", "privacidad.html")).mtimeMs;
  const env = { ...process.env };
  delete env.WEB_BUILD_MODE;
  const r = spawnSync(process.execPath, ["scripts/build.mjs"], { cwd: root, env, encoding: "utf8" });
  assert.notEqual(r.status, 0);
  assert.match(r.stderr, /modo publish/);
  assert.ok(r.stderr.includes(CONTROLLER_PLACEHOLDER));
  assert.equal(statSync(join(root, "public", "privacidad.html")).mtimeMs, before);
});

test("guardia de wrangler en modo publicación con el marcador: sale con error", { skip: placeholder ? false : "CONTROLLER_NAME ya está rellenado" }, () => {
  const env = { ...process.env };
  delete env.WEB_BUILD_MODE;
  const r = spawnSync(process.execPath, ["scripts/publish-guard.mjs"], { cwd: root, env, encoding: "utf8" });
  assert.notEqual(r.status, 0);
  assert.ok(r.stderr.includes(CONTROLLER_PLACEHOLDER));
});

test("wrangler.jsonc ejecuta la guardia antes de deploy, versions upload y dev", () => {
  assert.match(readFileSync(join(root, "wrangler.jsonc"), "utf8"), /"build": \{ "command": "node scripts\/publish-guard\.mjs" \}/);
});
