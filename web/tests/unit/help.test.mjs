// Pruebas del formulario de ayuda (src/help.js y src/help-form.js) sin wrangler: ASSETS sirve
// las páginas de public/, Turnstile (fetch) y el binding send_email son simulados.
// Ejecutar: npm test (después de npm run build).
import { test, beforeEach, afterEach } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import worker from "../../src/worker.js";
import { CSP, CSP_BASE, CSP_HELP, CANONICAL_HOST } from "../../src/headers.js";
import { TURNSTILE_VERIFY_URL, _resetRateLimit } from "../../src/help.js";
import {
  validateHelp, renderHelpForm, helpEmail, LIMITS, HELP_SENDER, SUBJECT_PREFIX, FORM_START, FORM_END,
} from "../../src/help-form.js";

const pub = join(dirname(fileURLToPath(import.meta.url)), "..", "..", "public");
const ORIGIN = `https://${CANONICAL_HOST}`;
const FILES = {
  "/ayuda": "ayuda.html",
  "/en/help": "en/help.html",
  "/ayuda/enviada": "ayuda/enviada.html",
  "/en/help/sent": "en/help/sent.html",
};

const assets = () => ({
  calls: [],
  async fetch(req) {
    const path = new URL(req.url).pathname;
    this.calls.push(`${req.method} ${path}`);
    if (!FILES[path]) return new Response("no", { status: 404 });
    return new Response(readFileSync(join(pub, FILES[path]), "utf8"), {
      headers: { "Content-Type": "text/html; charset=utf-8", ETag: '"abc"' },
    });
  },
});

function mailer({ fail = null } = {}) {
  return {
    sent: [],
    async send(msg) {
      if (fail) throw Object.assign(new Error("fallo simulado"), { code: fail });
      this.sent.push(msg);
      return { messageId: "id-1" };
    },
  };
}

const env = (over = {}) => ({
  ASSETS: assets(),
  SUPPORT_EMAIL: mailer(),
  SUPPORT_DESTINATION: "destino@example.test",
  TURNSTILE_SITE_KEY: "site-key-prueba",
  TURNSTILE_SECRET_KEY: "secret-prueba",
  ...over,
});

// Turnstile simulado: guarda las llamadas a siteverify y responde según `turnstile.ok`.
let turnstile;
const realFetch = globalThis.fetch;
beforeEach(() => {
  _resetRateLimit();
  turnstile = { ok: true, calls: [], throws: false };
  globalThis.fetch = async (url, init) => {
    assert.equal(String(url), TURNSTILE_VERIFY_URL);
    const body = init.body;
    turnstile.calls.push({ secret: body.get("secret"), response: body.get("response"), remoteip: body.get("remoteip") });
    if (turnstile.throws) throw new TypeError("sin red");
    return Response.json({ success: turnstile.ok, "error-codes": turnstile.ok ? [] : ["invalid-input-response"] });
  };
});
afterEach(() => {
  globalThis.fetch = realFetch;
});

const VALID = {
  name: "Ana Pérez",
  email: "ana@empresa.com",
  topic: "app",
  message: "La app no conecta por SFTP desde la versión 1.3.0.",
  consent: "yes",
  "cf-turnstile-response": "token-ok",
};

function post(path, fields, e = env(), headers = {}) {
  const body = new URLSearchParams(fields).toString();
  return worker.fetch(
    new Request(ORIGIN + path, {
      method: "POST",
      body,
      headers: { "Content-Type": "application/x-www-form-urlencoded", Origin: ORIGIN, "CF-Connecting-IP": "203.0.113.7", ...headers },
    }),
    e,
  );
}

// ---------- validateHelp ----------

const form = (o) => {
  const f = new FormData();
  for (const [k, v] of Object.entries(o)) f.append(k, v);
  return f;
};

test("validación: un envío correcto no tiene errores y normaliza espacios y saltos", () => {
  const { values, errors } = validateHelp(form({ ...VALID, name: "  Ana  ", message: "  hola\r\nmundo, qué tal  " }));
  assert.deepEqual(errors, {});
  assert.equal(values.name, "Ana");
  assert.equal(values.message, "hola\nmundo, qué tal");
  assert.equal(values.consent, true);
});

test("validación: correo obligatorio y con formato", () => {
  for (const email of ["", "ana", "ana@empresa", "ana@@empresa.com", "a na@empresa.com", "ana@empresa.com\nBcc: x@y.z", `${"a".repeat(65)}@empresa.com`, `ana@${"a".repeat(250)}.com`]) {
    assert.equal(validateHelp(form({ ...VALID, email })).errors.email, "email", JSON.stringify(email));
  }
  for (const email of ["ana@empresa.com", "a.b+c@sub.empresa.co.uk", "x_y@ex-ample.org"]) {
    assert.equal(validateHelp(form({ ...VALID, email })).errors.email, undefined, email);
  }
});

test("validación: nombre opcional, máximo y sin saltos de línea", () => {
  assert.equal(validateHelp(form({ ...VALID, name: "" })).errors.name, undefined);
  assert.equal(validateHelp(form({ ...VALID, name: "x".repeat(LIMITS.name) })).errors.name, undefined);
  assert.equal(validateHelp(form({ ...VALID, name: "x".repeat(LIMITS.name + 1) })).errors.name, "name");
  assert.equal(validateHelp(form({ ...VALID, name: "Ana\r\nBcc: x@y.z" })).errors.name, "name");
});

test("validación: tema de la lista, mensaje entre mínimo y máximo, casilla obligatoria", () => {
  assert.equal(validateHelp(form({ ...VALID, topic: "spam" })).errors.topic, "topic");
  assert.equal(validateHelp(form({ ...VALID, topic: "alpha" })).errors.topic, "topic", "la Alpha ya no es un tema");
  assert.equal(validateHelp(form({ ...VALID, topic: "" })).errors.topic, "topic");
  for (const t of ["app", "other"]) assert.equal(validateHelp(form({ ...VALID, topic: t })).errors.topic, undefined);
  assert.equal(validateHelp(form({ ...VALID, message: "corto" })).errors.message, "message");
  assert.equal(validateHelp(form({ ...VALID, message: "x".repeat(LIMITS.message + 1) })).errors.message, "message");
  assert.equal(validateHelp(form({ ...VALID, message: "é".repeat(LIMITS.message) })).errors.message, undefined, "cuenta caracteres, no bytes");
  assert.equal(validateHelp(form({ ...VALID, message: "hola\u0000 mundo largo" })).errors.message, "message");
  const { consent, ...sinCasilla } = VALID;
  assert.equal(validateHelp(form(sinCasilla)).errors.consent, "consent");
  assert.equal(validateHelp(form({ ...VALID, consent: "on" })).errors.consent, "consent");
});

// ---------- HTML del formulario ----------

test("formulario: etiquetas asociadas, límites, campo trampa oculto y casilla con enlace a privacidad", () => {
  for (const lang of ["es", "en"]) {
    const html = renderHelpForm(lang, { siteKey: "k" });
    for (const id of ["f-name", "f-email", "f-topic", "f-message", "f-consent", "f-website"]) {
      assert.match(html, new RegExp(`<label for="${id}"`), id);
      assert.match(html, new RegExp(`id="${id}"`), id);
    }
    assert.match(html, /<input id="f-email" name="email" type="email" autocomplete="email" required maxlength="254"/);
    assert.match(html, /<textarea id="f-message" name="message" rows="8" required minlength="10" maxlength="4000"/);
    assert.match(html, /<input id="f-consent" name="consent" type="checkbox" value="yes" required/);
    assert.match(html, /<div class="hp" aria-hidden="true">[\s\S]*name="website" type="text" tabindex="-1" autocomplete="off"/);
    assert.match(html, lang === "es" ? /href="\/privacidad#formulario-ayuda"/ : /href="\/en\/privacy#help-form"/);
    assert.match(html, /<div class="cf-turnstile" data-sitekey="k"/);
    assert.match(html, /<script src="https:\/\/challenges\.cloudflare\.com\/turnstile\/v0\/api\.js" async defer><\/script>/);
    assert.ok(html.startsWith(FORM_START) && html.endsWith(FORM_END));
  }
});

test("formulario con errores: resumen anunciado y enfocado, campos aria-invalid y descritos, valores escapados", () => {
  const html = renderHelpForm("es", {
    siteKey: "k",
    values: { email: '"><script>alert(1)</script>', message: "</textarea><b>x</b>", topic: "other" },
    errors: { email: "email", consent: "consent", general: "turnstile" },
  });
  assert.match(html, /<div class="error-summary" id="form-errors" role="alert" tabindex="-1" autofocus>/);
  assert.match(html, /<li><a href="#f-email">Escribe un correo válido/);
  assert.match(html, /<li><a href="#f-consent">Marca la casilla/);
  assert.match(html, /<li>No se ha podido completar la comprobación/);
  assert.match(html, /id="f-email"[^>]*aria-invalid="true" aria-describedby="f-email-hint f-email-error"/);
  assert.match(html, /<p class="field-error" id="f-email-error"><span class="sr-only">Error: <\/span>/);
  assert.doesNotMatch(html, /<script>alert|<b>x<\/b>/);
  assert.match(html, /value="&quot;&gt;&lt;script&gt;/);
  assert.match(html, /<option value="other" selected>/);
});

test("formulario sin configuración: aviso de no disponible y sin script de Turnstile", () => {
  const html = renderHelpForm("en", { siteKey: null });
  assert.match(html, /The form is not available right now/);
  assert.doesNotMatch(html, /challenges\.cloudflare\.com/);
});

test("correo: asunto con prefijo y tema en español, texto plano con los campos", () => {
  const { subject, text } = helpEmail("en", { ...VALID, topic: "app", consent: true });
  assert.equal(subject, `${SUBJECT_PREFIX} Problema con la app`);
  assert.ok(subject.startsWith("[ShareOn ayuda] "));
  assert.match(text, /^Tema: Problema con la app$/m);
  assert.match(text, /^Correo de respuesta: ana@empresa\.com$/m);
  assert.match(text, /^Idioma de la página: en$/m);
  assert.ok(text.includes(VALID.message));
});

// ---------- GET ----------

test("GET /ayuda y /en/help: formulario con el site key del entorno, CSP de Turnstile y sin ETag", async () => {
  for (const path of ["/ayuda", "/en/help"]) {
    const e = env();
    const r = await worker.fetch(new Request(ORIGIN + path, { headers: { "If-None-Match": '"abc"' } }), e);
    assert.equal(r.status, 200);
    const html = await r.text();
    assert.match(html, /data-sitekey="site-key-prueba"/);
    assert.equal((html.match(/<form /g) ?? []).length, 1);
    assert.doesNotMatch(html, /analytics-consent|databuddy/);
    assert.equal(r.headers.get("Content-Security-Policy"), CSP_HELP);
    assert.equal(r.headers.get("ETag"), null);
    assert.equal(r.headers.get("Cache-Control"), "public, max-age=0, must-revalidate");
    assert.deepEqual(e.ASSETS.calls, [`GET ${path}`]);
  }
});

test("CSP del formulario: exactamente como en master, sin ningún origen de DataBuddy", () => {
  assert.doesNotMatch(CSP_HELP, /unsafe-|\*/);
  assert.doesNotMatch(CSP_HELP, /databuddy/);
  assert.match(CSP_HELP, /default-src 'none'; script-src https:\/\/challenges\.cloudflare\.com; style-src 'sha256-/);
  assert.match(CSP_HELP, /img-src 'self'; font-src 'none'; connect-src 'self';/);
  assert.match(CSP_HELP, /form-action 'self'/);
  assert.match(CSP_HELP, /frame-src https:\/\/challenges\.cloudflare\.com/);
  assert.match(CSP_HELP, /frame-ancestors 'none'/);
  assert.notEqual(CSP_HELP, CSP);
  const rest = (c) => c.split("; ").filter((d) => !/^(script-src|form-action|frame-src|connect-src)/.test(d));
  assert.deepEqual(rest(CSP_HELP), rest(CSP));
});

test("confirmaciones del formulario: CSP base de master (sin Turnstile ni DataBuddy) y sin cargador", async () => {
  for (const path of ["/ayuda/enviada", "/en/help/sent"]) {
    const r = await worker.fetch(new Request(ORIGIN + path), env());
    assert.equal(r.status, 200, path);
    assert.equal(r.headers.get("Content-Security-Policy"), CSP_BASE, path);
    assert.notEqual(r.headers.get("Content-Security-Policy"), CSP_HELP, path);
    assert.doesNotMatch(await r.text(), /analytics-consent|databuddy/, path);
  }
});

test("HEAD /ayuda: cabeceras sin cuerpo", async () => {
  const r = await worker.fetch(new Request(`${ORIGIN}/ayuda`, { method: "HEAD" }), env());
  assert.equal(r.status, 200);
  assert.equal(await r.text(), "");
});

test("GET sin secretos configurados: aviso de no disponible", async () => {
  const r = await worker.fetch(new Request(`${ORIGIN}/ayuda`), env({ TURNSTILE_SECRET_KEY: undefined }));
  assert.equal(r.status, 200);
  const html = await r.text();
  assert.match(html, /El formulario no está disponible/);
  assert.doesNotMatch(html, /cf-turnstile/);
});

// ---------- POST ----------

test("POST válido: verifica Turnstile, envía el correo y redirige (303) a la confirmación", async () => {
  for (const [path, sent] of [["/ayuda", "/ayuda/enviada"], ["/en/help", "/en/help/sent"]]) {
    _resetRateLimit();
    const e = env();
    const r = await post(path, VALID, e);
    assert.equal(r.status, 303, path);
    assert.equal(r.headers.get("Location"), sent);
    assert.equal(r.headers.get("Cache-Control"), "no-store");
    assert.equal(e.SUPPORT_EMAIL.sent.length, 1);
    const m = e.SUPPORT_EMAIL.sent[0];
    assert.deepEqual(m.from, { email: HELP_SENDER, name: "ShareOn" });
    assert.equal(m.to, "destino@example.test");
    assert.equal(m.replyTo, "ana@empresa.com");
    assert.equal(m.subject, "[ShareOn ayuda] Problema con la app");
    assert.match(m.text, /La app no conecta por SFTP/);
    assert.equal(m.html, undefined);
  }
  assert.deepEqual(turnstile.calls.at(-1), { secret: "secret-prueba", response: "token-ok", remoteip: "203.0.113.7" });
});

test("POST multipart/form-data también se acepta", async () => {
  const e = env();
  const r = await worker.fetch(
    new Request(`${ORIGIN}/ayuda`, { method: "POST", body: form(VALID), headers: { Origin: ORIGIN } }),
    e,
  );
  assert.equal(r.status, 303);
  assert.equal(e.SUPPORT_EMAIL.sent.length, 1);
});

test("POST con errores: 400, formulario con los errores y los valores, sin Turnstile ni envío", async () => {
  const e = env();
  const r = await post("/ayuda", { ...VALID, email: "ana@", message: "corto", consent: "" }, e);
  assert.equal(r.status, 400);
  assert.equal(r.headers.get("Cache-Control"), "no-store");
  assert.equal(r.headers.get("Content-Security-Policy"), CSP_HELP);
  const html = await r.text();
  assert.match(html, /<title>Error: /);
  assert.match(html, /role="alert"/);
  assert.match(html, /href="#f-email"/);
  assert.match(html, /href="#f-message"/);
  assert.match(html, /href="#f-consent"/);
  assert.match(html, /value="ana@"/);
  assert.match(html, />corto<\/textarea>/);
  assert.match(html, /data-sitekey="site-key-prueba"/, "el widget vuelve a estar para reintentar");
  assert.equal(turnstile.calls.length, 0);
  assert.equal(e.SUPPORT_EMAIL.sent.length, 0);
});

test("campo trampa relleno: 303 a la confirmación sin verificar Turnstile ni enviar", async () => {
  const e = env();
  const r = await post("/en/help", { ...VALID, website: "http://spam.example" }, e);
  assert.equal(r.status, 303);
  assert.equal(r.headers.get("Location"), "/en/help/sent");
  assert.equal(turnstile.calls.length, 0);
  assert.equal(e.SUPPORT_EMAIL.sent.length, 0);
});

test("Turnstile rechazado, sin token o sin red: 400 con el error y sin envío", async () => {
  for (const setup of [
    () => { turnstile.ok = false; return VALID; },
    () => { const { "cf-turnstile-response": _, ...rest } = VALID; return rest; },
    () => { turnstile.throws = true; return VALID; },
  ]) {
    _resetRateLimit();
    turnstile.ok = true;
    turnstile.throws = false;
    const fields = setup();
    const e = env();
    const r = await post("/ayuda", fields, e);
    assert.equal(r.status, 400);
    assert.match(await r.text(), /No se ha podido completar la comprobación contra el spam/);
    assert.equal(e.SUPPORT_EMAIL.sent.length, 0);
  }
});

test("fallo del envío: 502 con el error, conservando los valores, sin exponer el destino", async () => {
  const e = env({ SUPPORT_EMAIL: mailer({ fail: "E_RECIPIENT_NOT_ALLOWED" }) });
  const errors = [];
  const orig = console.error;
  console.error = (...a) => errors.push(a.join(" "));
  try {
    const r = await post("/ayuda", VALID, e);
    assert.equal(r.status, 502);
    const html = await r.text();
    assert.match(html, /No se ha podido enviar la consulta/);
    assert.match(html, /value="ana@empresa\.com"/);
    assert.doesNotMatch(html, /destino@example\.test/);
  } finally {
    console.error = orig;
  }
  assert.deepEqual(errors, ["help: envío fallido (E_RECIPIENT_NOT_ALLOWED)"]);
});

test("sin destino, secretos o binding: 503 y no se envía nada", async () => {
  for (const missing of ["SUPPORT_DESTINATION", "TURNSTILE_SECRET_KEY", "TURNSTILE_SITE_KEY", "SUPPORT_EMAIL"]) {
    _resetRateLimit();
    const e = env({ [missing]: undefined });
    const r = await post("/ayuda", VALID, e);
    assert.equal(r.status, 503, missing);
    assert.match(await r.text(), /no está disponible/);
    assert.equal(turnstile.calls.length, 0);
  }
});

test("otro origen o tipo de contenido no admitido: 400 sin procesar", async () => {
  const e = env();
  let r = await post("/ayuda", VALID, e, { Origin: "https://otro.example" });
  assert.equal(r.status, 400);
  r = await worker.fetch(
    new Request(`${ORIGIN}/ayuda`, { method: "POST", body: JSON.stringify(VALID), headers: { "Content-Type": "application/json", Origin: ORIGIN } }),
    e,
  );
  assert.equal(r.status, 400);
  assert.equal(e.SUPPORT_EMAIL.sent.length, 0);
});

test("cuerpo demasiado grande: 413", async () => {
  const e = env();
  const r = await post("/ayuda", { ...VALID, message: "x".repeat(LIMITS.body + 1) }, e);
  assert.equal(r.status, 413);
  assert.equal(e.SUPPORT_EMAIL.sent.length, 0);
});

test("tasa: con el binding, el sexto envío por minuto de la misma IP recibe 429", async () => {
  const keys = [];
  let n = 0;
  const HELP_RATE_LIMIT = { async limit({ key }) { keys.push(key); return { success: ++n <= 5 }; } };
  const e = env({ HELP_RATE_LIMIT });
  for (let i = 0; i < 5; i++) assert.equal((await post("/ayuda", VALID, e)).status, 303);
  const r = await post("/ayuda", VALID, e);
  assert.equal(r.status, 429);
  assert.match(await r.text(), /Espera un minuto/);
  assert.equal(e.SUPPORT_EMAIL.sent.length, 5);
  assert.ok(keys.every((k) => k === "help:203.0.113.7"));
});

test("tasa: sin binding, límite aproximado en memoria por IP", async () => {
  const e = env();
  for (let i = 0; i < 5; i++) assert.equal((await post("/ayuda", VALID, e)).status, 303);
  assert.equal((await post("/ayuda", VALID, e)).status, 429);
  assert.equal((await post("/ayuda", VALID, e, { "CF-Connecting-IP": "198.51.100.1" })).status, 303, "otra IP no se ve afectada");
});

test("tasa: el campo trampa también cuenta", async () => {
  const e = env();
  for (let i = 0; i < 5; i++) await post("/ayuda", { ...VALID, website: "x" }, e);
  assert.equal((await post("/ayuda", VALID, e)).status, 429);
});

test("otros métodos en /ayuda: 405 con Allow", async () => {
  const r = await worker.fetch(new Request(`${ORIGIN}/ayuda`, { method: "PUT", body: "x" }), env());
  assert.equal(r.status, 405);
  assert.equal(r.headers.get("Allow"), "GET, HEAD, POST");
});

test("POST fuera del formulario sigue siendo 405", async () => {
  const r = await post("/privacidad", VALID);
  assert.equal(r.status, 405);
});

test("el repositorio no contiene la dirección de destino: solo el secreto SUPPORT_DESTINATION", () => {
  const root = join(dirname(fileURLToPath(import.meta.url)), "..", "..");
  const wr = readFileSync(join(root, "wrangler.jsonc"), "utf8");
  assert.doesNotMatch(wr, /"(destination_address|allowed_destination_addresses)"/);
  assert.match(wr, /"allowed_sender_addresses": \["ayuda-web@securecontacts\.app"\]/);
  // Únicas direcciones de correo en el código del worker: remitente y contacto público.
  for (const f of ["src/help.js", "src/help-form.js", "src/worker.js", "wrangler.jsonc"]) {
    const src = readFileSync(join(root, f), "utf8");
    const emails = (src.match(/[\w.+-]+@[\w-]+(?:\.[\w-]+)+/g) ?? []).filter((m) => m !== HELP_SENDER);
    assert.deepEqual(emails, [], f);
  }
});

test("ninguna dirección de correo en el formulario en ningún estado (errores, no disponible, noscript)", () => {
  const re = /[\w.!#$%&'*+/=?^`{|}~-]+@[\w-]+(?:\.[\w-]+)+/g;
  const allErrors = { name: "name", email: "email", topic: "topic", message: "message", consent: "consent" };
  for (const lang of ["es", "en"]) {
    for (const general of [undefined, "turnstile", "rate", "send", "unavailable", "request"]) {
      for (const siteKey of ["k", null, ""]) {
        const html = renderHelpForm(lang, { siteKey, errors: { ...allErrors, general } });
        assert.deepEqual(html.match(re) ?? [], [], `${lang} ${general} ${siteKey}`);
        assert.doesNotMatch(html, /mailto:|pie de página|footer/i);
      }
    }
  }
  assert.match(renderHelpForm("es", { siteKey: "k" }), /<noscript><p class="note">Este formulario necesita JavaScript para la verificación antispam/);
  assert.match(renderHelpForm("en", { siteKey: "k" }), /<noscript><p class="note">This form needs JavaScript for the Cloudflare Turnstile anti-spam check/);
  assert.match(renderHelpForm("es", { siteKey: null }), /no está disponible en este momento\. Vuelve a intentarlo más tarde\./);
});

test("GET ?tema=app / ?topic=app deja elegido el tema; un valor desconocido se ignora", async () => {
  for (const [url, selected] of [["/ayuda?tema=app", "app"], ["/en/help?topic=app", "app"], ["/ayuda?tema=alpha", null], ["/ayuda?tema=nada", null]]) {
    const html = await (await worker.fetch(new Request(ORIGIN + url), env())).text();
    if (selected) assert.match(html, new RegExp(`<option value="${selected}" selected>`), url);
    else assert.match(html, /<option value="" selected disabled>/, url);
  }
});
