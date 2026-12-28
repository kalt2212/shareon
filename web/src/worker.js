// Worker de https://shareon.securecontacts.app (dominio propio). No tiene URL de workers.dev ni
// de vista previa (workers_dev y preview_urls desactivados en wrangler.jsonc).
// Workers Static Assets sirve web/public; con run_worker_first este worker corre en
// todas las peticiones: redirige http -> https (y cualquier *.workers.dev al dominio propio), convierte
// las normalizaciones de URL en 301 y pone las cabeceras de seguridad y de caché. También
// atiende el formulario de ayuda (src/help.js).

import { withHeaders, LOCAL_HOSTS, CANONICAL_HOST } from "./headers.js";
import { GOOGLE_VERIFICATION_PATH, GOOGLE_VERIFICATION_BODY } from "./verification.js";
import { handleHelp, helpLang } from "./help.js";

function redirect(location, url) {
  return withHeaders(new Response(null, { status: 301, headers: { Location: location } }), url);
}

async function handle(request, env) {
  const url = new URL(request.url);

  // Defensa: workers_dev está desactivado, pero si llegara una petición por *.workers.dev, va al
  // dominio propio con la misma ruta y query.
  if (url.hostname.endsWith(".workers.dev")) {
    return redirect(`https://${CANONICAL_HOST}${url.pathname}${url.search}`, url);
  }

  if (url.protocol === "http:" && !LOCAL_HOSTS.has(url.hostname)) {
    const target = new URL(url);
    target.protocol = "https:";
    return redirect(target.toString(), url);
  }

  // Formulario de ayuda (/ayuda, /en/help): GET, HEAD y POST (src/help.js).
  if (helpLang(url.pathname)) return withHeaders(await handleHelp(request, env, url), url);

  if (request.method !== "GET" && request.method !== "HEAD") {
    return withHeaders(new Response("Method Not Allowed", { status: 405, headers: { Allow: "GET, HEAD" } }), url);
  }

  if (url.pathname === GOOGLE_VERIFICATION_PATH) {
    const body = request.method === "HEAD" ? null : GOOGLE_VERIFICATION_BODY;
    return withHeaders(new Response(body, { status: 200, headers: { "Content-Type": "text/html; charset=utf-8" } }), url);
  }

  const response = await env.ASSETS.fetch(request);

  // html_handling responde 307 al normalizar (/index.html -> /, /para-it.html -> /para-it,
  // /en -> /en/). Son permanentes: 301. La configuración de assets no permite elegirlo.
  if (response.status === 307 && response.headers.has("Location")) {
    return redirect(new URL(response.headers.get("Location"), url).toString(), url);
  }

  return withHeaders(response, url);
}

export default { fetch: handle };
