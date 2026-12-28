// Responsable del tratamiento. Figura a título personal y solo
// en el apartado «Responsable y contacto» de /privacidad y /en/privacy, una vez por idioma.
//
// Para publicar: sustituye el marcador por el nombre, ejecuta `npm run build` y haz commit de
// public/. Mientras sea el marcador, el build normal (modo publicación) falla; solo
// `WEB_BUILD_MODE=draft` lo admite (scripts/publish-guard.mjs).
import { esc } from "./helpers.mjs";

export const CONTROLLER_PLACEHOLDER = "[[NOMBRE_RESPONSABLE]]";
export const CONTROLLER_NAME = "Adrian Martinez Garcia";

// Texto visible y legible; data-nosnippet pide a los buscadores que no lo usen en fragmentos.
export const controllerSpan = () => `<span data-nosnippet>${esc(CONTROLLER_NAME)}</span>`;
