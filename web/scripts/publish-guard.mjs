// Impide publicar la web con el responsable sin rellenar (ADR-87).
//
// Modo publicación (por defecto): CONTROLLER_NAME no puede ser el marcador. Modo borrador
// (WEB_BUILD_MODE=draft): se admite el marcador, para revisar el apartado antes de tener el nombre.
//
// - scripts/build.mjs llama a controllerProblems() antes de tocar public/.
// - wrangler.jsonc ejecuta este fichero como build de `wrangler deploy`, `versions upload` y
//   `dev`: además comprueba que public/ (lo que se sube) no contiene el marcador.
import { readFileSync, readdirSync } from "node:fs";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { CONTROLLER_NAME, CONTROLLER_PLACEHOLDER } from "../content/controller.mjs";

export const buildMode = (env = process.env) => (env.WEB_BUILD_MODE === "draft" ? "draft" : "publish");

export function controllerProblems({ name = CONTROLLER_NAME, mode = buildMode() } = {}) {
  const problems = [];
  if (typeof name !== "string" || !name.trim()) problems.push("CONTROLLER_NAME está vacío.");
  else {
    if (name.includes("@")) problems.push("CONTROLLER_NAME no puede contener «@».");
    if (/[<>]/.test(name)) problems.push("CONTROLLER_NAME no puede contener «<» ni «>».");
    if (name.includes(CONTROLLER_PLACEHOLDER) && mode !== "draft") {
      problems.push(
        `CONTROLLER_NAME sigue siendo el marcador ${CONTROLLER_PLACEHOLDER} (content/controller.mjs). ` +
          "Rellena el nombre antes de publicar, o usa WEB_BUILD_MODE=draft para un borrador.",
      );
    }
  }
  return problems;
}

function* files(dir) {
  for (const e of readdirSync(dir, { withFileTypes: true })) {
    const p = join(dir, e.name);
    if (e.isDirectory()) yield* files(p);
    else if (/\.(html|txt|xml)$/.test(e.name)) yield p;
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const mode = buildMode();
  const problems = controllerProblems({ mode });
  if (mode !== "draft") {
    const pub = join(dirname(fileURLToPath(import.meta.url)), "..", "public");
    for (const f of files(pub)) {
      if (readFileSync(f, "utf8").includes(CONTROLLER_PLACEHOLDER)) problems.push(`${f} contiene el marcador ${CONTROLLER_PLACEHOLDER}.`);
    }
  }
  if (problems.length) {
    console.error(`publish-guard (modo ${mode}):\n- ${problems.join("\n- ")}`);
    process.exit(1);
  }
  console.log(`publish-guard: OK (modo ${mode}).`);
}
