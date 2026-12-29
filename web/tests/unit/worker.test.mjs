// Pruebas del worker con un ASSETS falso (sin wrangler). Ejecutar: npm test
import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../../src/worker.js";
import { readFileSync } from "node:fs";
import {
  cacheControlFor,
  CSP,
  CSP_BASE,
  CANONICAL_HOST,
  DATABUDDY_SCRIPT_URL,
  ANALYTICS_LOADER_PATH,
  DATABUDDY_BASKET,
  cspFor,
  withUtf8Charset,
} from "../../src/headers.js";
import { ORIGIN as SITE_ORIGIN, ANALYTICS_ENABLED } from "../../site.config.mjs";

const assets = (status = 200, headers = { "Content-Type": "text/html; charset=utf-8" }) => ({
  calls: [],
  async fetch(req) {
    this.calls.push(req.url);
    return new Response([301, 307, 404].includes(status) ? null : "ok", { status, headers });
  },
});
const get = (url, env = { ASSETS: assets() }, init) => worker.fetch(new Request(url, init), env);
const ORIGIN = `https://${CANONICAL_HOST}`;
// workers_dev y preview_urls están desactivados en wrangler.jsonc; si alguna vez llegara una
// petición por un host *.workers.dev, el worker la manda al dominio propio.
const WORKERS_DEV = "shareon-web.ejemplo.workers.dev";

test("wrangler.jsonc: sin URL de workers.dev ni URL de vista previa", () => {
  const wr = readFileSync(new URL("../../wrangler.jsonc", import.meta.url), "utf8");
  assert.match(wr, /"workers_dev": false,/);
  assert.match(wr, /"preview_urls": false,/);
});

test("cualquier host *.workers.dev redirige con 301 al dominio propio conservando ruta y query, sin tocar ASSETS", async () => {
  const env = { ASSETS: assets() };
  for (const [from, to] of [
    [`https://${WORKERS_DEV}/`, `${ORIGIN}/`],
    [`https://${WORKERS_DEV}/para-it?x=1&y=2`, `${ORIGIN}/para-it?x=1&y=2`],
    [`https://${WORKERS_DEV}/en/for-it?a=%20b#frag`, `${ORIGIN}/en/for-it?a=%20b`],
    [`http://${WORKERS_DEV}/seguridad`, `${ORIGIN}/seguridad`],
    [`https://abcd1234-${WORKERS_DEV}/no-existe.html`, `${ORIGIN}/no-existe.html`],
    [`https://${WORKERS_DEV}/googlea261a31bdc968f89.html`, `${ORIGIN}/googlea261a31bdc968f89.html`],
  ]) {
    const r = await get(from, env);
    assert.equal(r.status, 301, from);
    assert.equal(r.headers.get("Location"), to, from);
    assert.equal(r.headers.get("X-Robots-Tag"), "noindex", from);
    assert.equal(r.headers.get("Strict-Transport-Security"), "max-age=31536000; includeSubDomains", from);
  }
  const post = await get(`https://${WORKERS_DEV}/ayuda`, env, { method: "POST" });
  assert.equal(post.status, 301);
  assert.equal(env.ASSETS.calls.length, 0);
});

test("el código no nombra ningún subdominio de workers.dev concreto", () => {
  for (const f of ["../../src/worker.js", "../../src/headers.js", "../../wrangler.jsonc", "../../site.config.mjs"]) {
    const src = readFileSync(new URL(f, import.meta.url), "utf8");
    assert.doesNotMatch(src, /[a-z0-9-]+\.[a-z0-9-]+\.workers\.dev/, f);
  }
});

test("http:// redirige con 301 a https:// conservando ruta y query, sin tocar ASSETS", async () => {
  const env = { ASSETS: assets() };
  const r = await get(`http://${CANONICAL_HOST}/para-it?x=1&y=2`, env);
  assert.equal(r.status, 301);
  assert.equal(r.headers.get("Location"), `${ORIGIN}/para-it?x=1&y=2`);
  assert.equal(r.headers.get("Strict-Transport-Security"), "max-age=31536000; includeSubDomains");
  assert.equal(env.ASSETS.calls.length, 0);
});

test("http://localhost no redirige (wrangler dev)", async () => {
  const r = await get("http://localhost:8797/");
  assert.equal(r.status, 200);
});

test("las páginas llevan todas las cabeceras de seguridad y no se marcan noindex en el host canónico", async () => {
  const r = await get(`${ORIGIN}/privacidad`);
  assert.equal(r.status, 200);
  assert.equal(r.headers.get("Strict-Transport-Security"), "max-age=31536000; includeSubDomains");
  assert.equal(r.headers.get("Content-Security-Policy"), CSP);
  assert.equal(r.headers.get("X-Content-Type-Options"), "nosniff");
  assert.equal(r.headers.get("Referrer-Policy"), "strict-origin-when-cross-origin");
  assert.equal(r.headers.get("X-Frame-Options"), "DENY");
  assert.match(r.headers.get("Permissions-Policy"), /camera=\(\).*microphone=\(\)/);
  assert.equal(r.headers.get("Cache-Control"), "public, max-age=0, must-revalidate");
  assert.equal(r.headers.get("X-Robots-Tag"), null);
});

const ON = { skip: ANALYTICS_ENABLED ? false : "analítica apagada: lo cubre analytics-switch.test.mjs" };

test("analítica apagada: CSP sin scripts ni DataBuddy en ninguna página (ADR-146; la de ayuda, en help.test.mjs)", { skip: ANALYTICS_ENABLED ? "analítica encendida" : false }, async () => {
  assert.equal(CSP, CSP_BASE);
  for (const path of ["/", "/privacidad", "/en/", "/en/privacy", "/no-existe", "/ayuda/enviada", "/en/help/sent"]) {
    const csp = (await get(`${ORIGIN}${path}`)).headers.get("Content-Security-Policy");
    assert.doesNotMatch(csp, /databuddy|analytics-consent/, path);
    assert.match(csp, /connect-src 'self';/, path);
    assert.match(csp, /script-src 'none';/, path);
  }
});

test("CSP mínima: cargador con url.origin (CSP3), sin URL fijas de entorno ni unsafe-*", ON, () => {
  assert.doesNotMatch(CSP, /unsafe-|\*/);
  assert.equal(DATABUDDY_SCRIPT_URL, "https://cdn.databuddy.cc/databuddy.2026-12-21.1.js");
  assert.equal(ANALYTICS_LOADER_PATH, "/assets/analytics-consent.js");
  assert.equal(DATABUDDY_BASKET, "https://basket.databuddy.cc");
  assert.match(CSP, /default-src 'none'/);
  assert.equal(CSP, cspFor(ORIGIN));
  assert.ok(CSP.includes(`script-src ${DATABUDDY_SCRIPT_URL} ${ORIGIN}/assets/analytics-consent.js;`), CSP);
  const scriptSrc = CSP.match(/script-src ([^;]+);/)[1];
  assert.ok(!scriptSrc.includes("'self'") && !scriptSrc.includes("https://cdn.databuddy.cc "), scriptSrc);
  assert.ok(CSP.includes("img-src 'self';"), "sin img-src de DataBuddy");
  assert.ok(CSP.includes(`connect-src 'self' ${DATABUDDY_BASKET};`), CSP);
  assert.match(CSP, /style-src 'sha256-[A-Za-z0-9+/]+=*'(?: 'sha256-[A-Za-z0-9+/]+=*')*;/);
  assert.match(CSP, /frame-ancestors 'none'/);
  assert.match(CSP, /base-uri 'none'/);
  assert.match(CSP, /object-src 'none'/);
  assert.doesNotMatch(readFileSync(new URL("../../src/headers.js", import.meta.url), "utf8"), /localhost:8797|127\.0\.0\.1:8797/);
});

test("withHeaders deriva el cargador de url.origin en producción y en ensayo", ON, async () => {
  const prod = await get(`${ORIGIN}/privacidad`);
  assert.equal(prod.headers.get("Content-Security-Policy"), CSP);
  assert.ok(prod.headers.get("Content-Security-Policy").includes(`${ORIGIN}/assets/analytics-consent.js`));

  const local = await get("http://localhost:8797/");
  assert.equal(local.headers.get("Content-Security-Policy"), cspFor("http://localhost:8797"));
  assert.ok(local.headers.get("Content-Security-Policy").includes("http://localhost:8797/assets/analytics-consent.js"));
  assert.doesNotMatch(local.headers.get("Content-Security-Policy"), new RegExp(ORIGIN.replace(/\./g, "\\.") + "/assets/analytics-consent"));

  const preview = await get("https://preview.example.test/");
  assert.equal(preview.headers.get("Content-Security-Policy"), cspFor("https://preview.example.test"));
  assert.ok(preview.headers.get("Content-Security-Policy").includes("https://preview.example.test/assets/analytics-consent.js"));
});

test("307 de html_handling se convierte en 301", async () => {
  const env = { ASSETS: assets(307, { Location: "/para-it" }) };
  const r = await get(`${ORIGIN}/para-it.html`, env);
  assert.equal(r.status, 301);
  assert.equal(r.headers.get("Location"), `${ORIGIN}/para-it`);
});

test("404 conserva el estado, lleva cabeceras y no se cachea", async () => {
  const r = await get(`${ORIGIN}/no-existe`, { ASSETS: assets(404) });
  assert.equal(r.status, 404);
  assert.equal(r.headers.get("Cache-Control"), "no-store");
  assert.equal(r.headers.get("X-Content-Type-Options"), "nosniff");
});

test("métodos distintos de GET y HEAD: 405", async () => {
  const r = await get(`${ORIGIN}/`, undefined, { method: "POST" });
  assert.equal(r.status, 405);
  assert.equal(r.headers.get("Allow"), "GET, HEAD");
});

test("Cache-Control: assets con hash immutable, HTML revalida, resto 1 h", () => {
  assert.equal(cacheControlFor("/assets/og-f2b02f9c.jpg", "image/jpeg"), "public, max-age=31536000, immutable");
  assert.equal(cacheControlFor("/assets/logo-64-805a880a.webp", "image/webp"), "public, max-age=31536000, immutable");
  assert.equal(cacheControlFor("/assets/og.jpg", "image/jpeg"), "public, max-age=3600, must-revalidate");
  assert.equal(cacheControlFor("/", "text/html; charset=utf-8"), "public, max-age=0, must-revalidate");
  assert.equal(cacheControlFor("/favicon.ico", "image/x-icon"), "public, max-age=3600, must-revalidate");
});

test("verificación de Google: cuerpo exacto, text/html, sin tocar ASSETS", async () => {
  const env = { ASSETS: assets() };
  const r = await get(`${ORIGIN}/googlea261a31bdc968f89.html`, env);
  assert.equal(r.status, 200);
  assert.equal(r.headers.get("Content-Type"), "text/html; charset=utf-8");
  assert.equal(await r.text(), "google-site-verification: googlea261a31bdc968f89.html");
  assert.equal(r.headers.get("Content-Security-Policy"), CSP);
  assert.equal(env.ASSETS.calls.length, 0);
  const h = await get(`${ORIGIN}/googlea261a31bdc968f89.html`, env, { method: "HEAD" });
  assert.equal(h.status, 200);
  assert.equal(await h.text(), "");
  assert.equal((await get(`http://${CANONICAL_HOST}/googlea261a31bdc968f89.html`, env)).status, 301);
});

test("Content-Type añade charset=utf-8 en HTML, texto plano y XML sin duplicar ni tocar binarios", async () => {
  assert.equal(withUtf8Charset("text/html"), "text/html; charset=utf-8");
  assert.equal(withUtf8Charset("text/html; charset=utf-8"), "text/html; charset=utf-8");
  assert.equal(withUtf8Charset("text/plain"), "text/plain; charset=utf-8");
  assert.equal(withUtf8Charset("application/xml"), "application/xml; charset=utf-8");
  assert.equal(withUtf8Charset("image/webp"), "image/webp");
  assert.equal(withUtf8Charset(null), null);

  for (const [path, raw, expected] of [
    ["/", "text/html", "text/html; charset=utf-8"],
    ["/en/", "text/html", "text/html; charset=utf-8"],
    ["/robots.txt", "text/plain", "text/plain; charset=utf-8"],
    ["/llms.txt", "text/plain", "text/plain; charset=utf-8"],
    ["/.well-known/security.txt", "text/plain", "text/plain; charset=utf-8"],
    ["/sitemap.xml", "application/xml", "application/xml; charset=utf-8"],
    ["/assets/logo-64-805a880a.webp", "image/webp", "image/webp"],
  ]) {
    const r = await get(`${ORIGIN}${path}`, { ASSETS: assets(200, { "Content-Type": raw }) });
    assert.equal(r.headers.get("Content-Type"), expected, path);
    assert.equal(r.headers.get("X-Content-Type-Options"), "nosniff", path);
    assert.equal(r.headers.get("X-Frame-Options"), "DENY", path);
    assert.equal(r.headers.get("Strict-Transport-Security"), "max-age=31536000; includeSubDomains", path);
  }
  const notFound = await get(`${ORIGIN}/no-existe`, { ASSETS: assets(404, { "Content-Type": "text/html" }) });
  assert.equal(notFound.status, 404);
  assert.equal(notFound.headers.get("Content-Type"), "text/html; charset=utf-8");
});
