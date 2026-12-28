// Formulario de ayuda contra el Worker en marcha (mismo BASE_URL que site.test.mjs).
// En local, `npm run dev` usa las claves de prueba de Turnstile (siempre aceptan) y el binding
// send_email simulado de wrangler (no envía nada: lo escribe en la consola y en .wrangler/tmp).
// Fuera de local solo se hacen envíos que no llegan a enviar correo (errores y campo trampa).
// Cada ejecución hace 3 POST que cuentan para el límite de 5 por minuto y por IP.
import { test } from "node:test";
import assert from "node:assert/strict";

const BASE = (process.env.BASE_URL ?? "http://127.0.0.1:8797").replace(/\/$/, "");
const LOCAL = /^http:\/\/(localhost|127\.0\.0\.1)/.test(BASE);
const get = (path, init = {}) => fetch(BASE + path, { redirect: "manual", ...init });
const post = (path, fields, headers = {}) =>
  get(path, {
    method: "POST",
    body: new URLSearchParams(fields),
    headers: { Origin: new URL(BASE).origin, ...headers },
  });

const VALID = {
  name: "Prueba e2e",
  email: "prueba-e2e@example.com",
  topic: "other",
  message: "Mensaje de prueba automática del formulario de ayuda.",
  consent: "yes",
  // Token de prueba de Turnstile (lo aceptan las secret keys de prueba).
  "cf-turnstile-response": "XXXX.DUMMY.TOKEN.XXXX",
};

for (const [path, lang] of [["/ayuda", "es"], ["/en/help", "en"]]) {
  test(`${path}: 200, CSP con Turnstile, widget con site key y campos etiquetados`, async () => {
    const r = await get(path);
    assert.equal(r.status, 200);
    const csp = r.headers.get("content-security-policy");
    assert.match(csp, /^default-src 'none'; script-src https:\/\/challenges\.cloudflare\.com; style-src 'sha256-/);
    assert.doesNotMatch(csp, /databuddy/);
    assert.match(csp, /img-src 'self'; font-src 'none'; connect-src 'self';/);
    assert.match(csp, /form-action 'self'/);
    assert.match(csp, /frame-src https:\/\/challenges\.cloudflare\.com/);
    assert.match(csp, /frame-ancestors 'none'/);
    assert.equal(r.headers.get("x-frame-options"), "DENY");
    assert.equal(r.headers.get("cache-control"), "public, max-age=0, must-revalidate");
    const html = await r.text();
    assert.match(html, new RegExp(`<html lang="${lang}">`));
    assert.match(html, new RegExp(`<form class="help-form" method="post" action="${path}"`));
    assert.match(html, /<div class="cf-turnstile" data-sitekey="[^"]+"/);
    assert.match(html, /<script src="https:\/\/challenges\.cloudflare\.com\/turnstile\/v0\/api\.js" async defer><\/script>/);
    assert.doesNotMatch(html, /analytics-consent|databuddy/i);
    for (const id of ["f-name", "f-email", "f-topic", "f-message", "f-consent"]) assert.match(html, new RegExp(`<label for="${id}"`), id);
  });
}

test("confirmaciones: 200, noindex, CSP sin DataBuddy y sin cargador", async () => {
  for (const p of ["/ayuda/enviada", "/en/help/sent"]) {
    const r = await get(p);
    assert.equal(r.status, 200, p);
    const csp = r.headers.get("content-security-policy");
    assert.doesNotMatch(csp, /databuddy|challenges\.cloudflare\.com/, p);
    assert.match(csp, /^default-src 'none'; script-src 'none';/, p);
    const html = await r.text();
    assert.doesNotMatch(html, /analytics-consent|<script[^>]+databuddy/i, p);
    assert.match(html, /<meta name="robots" content="noindex">/);
  }
});

test("POST con errores: 400, resumen de errores anunciado y campos marcados", async () => {
  const r = await post("/ayuda", { ...VALID, email: "no-es-un-correo", consent: "" });
  assert.equal(r.status, 400);
  assert.equal(r.headers.get("cache-control"), "no-store");
  const html = await r.text();
  assert.match(html, /<div class="error-summary" id="form-errors" role="alert" tabindex="-1" autofocus>/);
  assert.match(html, /id="f-email"[^>]*aria-invalid="true"/);
  assert.match(html, /id="f-consent"[^>]*aria-invalid="true"/);
  assert.match(html, /value="no-es-un-correo"/);
});

test("POST con el campo trampa: 303 a la confirmación (no se envía nada)", async () => {
  const r = await post("/en/help", { ...VALID, website: "https://spam.example" });
  assert.equal(r.status, 303);
  assert.equal(new URL(r.headers.get("location"), BASE).pathname, "/en/help/sent");
});

test("POST desde otro origen: 400", async () => {
  const r = await post("/ayuda", VALID, { Origin: "https://otro.example" });
  assert.equal(r.status, 400);
});

test("POST válido: 303 a la confirmación (local: Turnstile de prueba y correo simulado)", { skip: LOCAL ? false : "solo en local: enviaría un correo real" }, async () => {
  const r = await post("/ayuda", VALID);
  assert.equal(r.status, 303);
  assert.equal(new URL(r.headers.get("location"), BASE).pathname, "/ayuda/enviada");
});

test("?tema=app deja elegido el tema y la página no muestra ninguna dirección de correo", async () => {
  for (const [p, opt] of [["/ayuda?tema=app", "app"], ["/en/help?topic=app", "app"]]) {
    const html = await (await get(p)).text();
    assert.match(html, new RegExp(`<option value="${opt}" selected>`), p);
    assert.deepEqual(html.match(/[\w.+-]+@[\w-]+(?:\.[\w-]+)+/g) ?? [], [], p);
  }
});
