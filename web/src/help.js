// Endpoint del formulario de ayuda: GET pinta el formulario con el widget de Turnstile y POST
// valida y envía la consulta por correo con el binding send_email (Cloudflare Email Routing).
//
// Configuración (web/RUNBOOK.md, «Formulario de ayuda»), nunca en el repositorio:
//   SUPPORT_DESTINATION   secreto: dirección de destino, verificada en Email Routing.
//   TURNSTILE_SECRET_KEY  secreto: secret key del widget de Turnstile.
//   TURNSTILE_SITE_KEY    secreto o variable: site key del widget (es pública, pero se configura
//                         fuera del repositorio junto con el secret).
// Bindings (wrangler.jsonc): SUPPORT_EMAIL (send_email, solo desde HELP_SENDER) y
// HELP_RATE_LIMIT (ratelimits). Si falta algo, el formulario se muestra como no disponible y
// el POST responde 503 sin enviar nada.

import {
  HELP_PATHS, SENT_PATHS, HELP_SENDER, LIMITS, TEXT, TOPICS, TOPIC_PARAM,
  validateHelp, renderHelpForm, replaceHelpForm, helpEmail,
} from "./help-form.js";

export const TURNSTILE_VERIFY_URL = "https://challenges.cloudflare.com/turnstile/v0/siteverify";
// Límite de envíos por IP si el binding HELP_RATE_LIMIT no existe (p. ej., en pruebas): por
// isolate y aproximado. En producción manda el binding (5 por minuto, wrangler.jsonc).
const FALLBACK_LIMIT = 5;
const FALLBACK_WINDOW_MS = 60_000;
const fallbackHits = new Map();

export const helpLang = (pathname) => Object.keys(HELP_PATHS).find((l) => HELP_PATHS[l] === pathname) ?? null;

export const helpConfigured = (env) =>
  Boolean(env.TURNSTILE_SITE_KEY && env.TURNSTILE_SECRET_KEY && env.SUPPORT_DESTINATION && env.SUPPORT_EMAIL);

// La página estática de ASSETS, sin cabeceras condicionales (el cuerpo cambia en el worker).
async function staticPage(env, url) {
  const res = await env.ASSETS.fetch(new Request(url.toString(), { method: "GET" }));
  if (res.status !== 200) return null;
  return { html: await res.text(), headers: res.headers };
}

function htmlResponse(html, status, baseHeaders, head = false) {
  const headers = new Headers(baseHeaders);
  headers.delete("ETag");
  headers.delete("Content-Length");
  headers.set("Content-Type", "text/html; charset=utf-8");
  return new Response(head ? null : html, { status, headers });
}

// Página del formulario con el widget (o el aviso de no disponible) y, si hay, los errores.
async function renderPage(env, url, lang, { status = 200, values, errors, head = false } = {}) {
  const page = await staticPage(env, url);
  if (!page) return env.ASSETS.fetch(new Request(url.toString(), { method: head ? "HEAD" : "GET" }));
  const siteKey = helpConfigured(env) ? env.TURNSTILE_SITE_KEY : null;
  let html = replaceHelpForm(page.html, renderHelpForm(lang, { siteKey, values, errors }));
  if (errors && Object.keys(errors).length) html = html.replace("<title>", "<title>Error: ");
  return htmlResponse(html, status, page.headers, head);
}

function rateLimitFallback(key, now = Date.now()) {
  const hits = (fallbackHits.get(key) ?? []).filter((t) => now - t < FALLBACK_WINDOW_MS);
  if (hits.length >= FALLBACK_LIMIT) {
    fallbackHits.set(key, hits);
    return false;
  }
  hits.push(now);
  fallbackHits.set(key, hits);
  if (fallbackHits.size > 10_000) fallbackHits.clear();
  return true;
}

async function allowed(env, ip) {
  if (env.HELP_RATE_LIMIT?.limit) {
    try {
      const { success } = await env.HELP_RATE_LIMIT.limit({ key: `help:${ip}` });
      return success;
    } catch {
      return rateLimitFallback(ip);
    }
  }
  return rateLimitFallback(ip);
}

export async function verifyTurnstile(secret, token, ip) {
  if (!token || token.length > 2048) return false;
  const body = new FormData();
  body.append("secret", secret);
  body.append("response", token);
  if (ip) body.append("remoteip", ip);
  try {
    const res = await fetch(TURNSTILE_VERIFY_URL, { method: "POST", body });
    if (!res.ok) return false;
    const data = await res.json();
    return data?.success === true;
  } catch {
    return false;
  }
}

const FORM_TYPES = /^(application\/x-www-form-urlencoded|multipart\/form-data)\b/i;

export async function handleHelp(request, env, url) {
  const lang = helpLang(url.pathname);
  if (request.method === "GET" || request.method === "HEAD") {
    // ?tema=app (o ?topic=app en inglés) deja elegido el tema; un valor desconocido se ignora.
    const topic = url.searchParams.get(TOPIC_PARAM[lang]);
    const values = TOPICS.includes(topic) ? { topic } : undefined;
    return renderPage(env, url, lang, { head: request.method === "HEAD", values });
  }
  if (request.method !== "POST") {
    return new Response("Method Not Allowed", { status: 405, headers: { Allow: "GET, HEAD, POST" } });
  }

  // Petición mal formada o de otro origen: no se procesa.
  const origin = request.headers.get("Origin");
  const contentLength = Number(request.headers.get("Content-Length") ?? 0);
  if ((origin && origin !== url.origin) || !FORM_TYPES.test(request.headers.get("Content-Type") ?? "")) {
    return renderPage(env, url, lang, { status: 400, errors: { general: "request" } });
  }
  if (contentLength > LIMITS.body) {
    return renderPage(env, url, lang, { status: 413, errors: { general: "request" } });
  }
  let form;
  try {
    const raw = await request.arrayBuffer();
    if (raw.byteLength > LIMITS.body) return renderPage(env, url, lang, { status: 413, errors: { general: "request" } });
    form = await new Request(url.toString(), {
      method: "POST",
      headers: { "Content-Type": request.headers.get("Content-Type") },
      body: raw,
    }).formData();
  } catch {
    return renderPage(env, url, lang, { status: 400, errors: { general: "request" } });
  }

  const ip = request.headers.get("CF-Connecting-IP") ?? "local";
  const { values, errors } = validateHelp(form);

  if (!(await allowed(env, ip))) {
    return renderPage(env, url, lang, { status: 429, values, errors: { general: "rate" } });
  }

  // Campo trampa: un humano no lo ve ni lo rellena. Se responde como si se hubiera enviado,
  // para no dar pistas, y no se envía nada.
  const trap = form.get("website");
  if (typeof trap === "string" && trap.trim() !== "") {
    return new Response(null, { status: 303, headers: { Location: SENT_PATHS[lang] } });
  }

  if (Object.keys(errors).length) {
    return renderPage(env, url, lang, { status: 400, values, errors });
  }

  if (!helpConfigured(env)) {
    return renderPage(env, url, lang, { status: 503, values, errors: { general: "unavailable" } });
  }

  const token = form.get("cf-turnstile-response");
  if (!(await verifyTurnstile(env.TURNSTILE_SECRET_KEY, typeof token === "string" ? token : "", ip))) {
    return renderPage(env, url, lang, { status: 400, values, errors: { general: "turnstile" } });
  }

  const { subject, text } = helpEmail(lang, values, { date: new Date().toISOString() });
  try {
    await env.SUPPORT_EMAIL.send({
      from: { email: HELP_SENDER, name: "ShareOn" },
      to: env.SUPPORT_DESTINATION,
      replyTo: values.email,
      subject,
      text,
    });
  } catch (e) {
    // Solo el código de error: ni el destino ni los datos de la consulta van al registro.
    console.error(`help: envío fallido (${e?.code ?? e?.name ?? "error"})`);
    return renderPage(env, url, lang, { status: 502, values, errors: { general: "send" } });
  }

  return new Response(null, { status: 303, headers: { Location: SENT_PATHS[lang] } });
}

// Para las pruebas.
export const _resetRateLimit = () => fallbackHits.clear();
export { TEXT };
