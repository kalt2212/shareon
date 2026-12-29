// Pruebas contra el Worker en marcha (wrangler dev, una URL de vista previa o producción).
//   npm run dev                         # en otra terminal
//   npm run test:e2e                    # BASE_URL=http://127.0.0.1:8797 por defecto
//   BASE_URL=https://shareon.securecontacts.app npm run test:e2e
// Comprueba cabeceras, redirecciones, 404 y rastrea todos los enlaces internos.
import { test } from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import { ANALYTICS_ENABLED } from "../../site.config.mjs";

const BASE = (process.env.BASE_URL ?? "http://127.0.0.1:8797").replace(/\/$/, "");
const LOCAL = /^http:\/\/(localhost|127\.0\.0\.1)/.test(BASE);
const get = (path, init = {}) => fetch(BASE + path, { redirect: "manual", ...init });

const PAGES = ["/", "/sincronizar-android-nas-smb", "/en/sync-android-nas-smb", "/para-it", "/seguridad", "/protocolos", "/cambios", "/privacidad",
  "/en/", "/en/for-it", "/en/security", "/en/protocols", "/en/changelog", "/en/privacy"];

const REQUIRED = {
  "strict-transport-security": /^max-age=31536000; includeSubDomains$/,
  "content-security-policy": !ANALYTICS_ENABLED
    ? /^default-src 'none'; script-src 'none'; style-src 'sha256-[^;]*; img-src 'self'; font-src 'none'; connect-src 'self'; .*frame-ancestors 'none'/
    : /^default-src 'none'; script-src https:\/\/cdn\.databuddy\.cc\/databuddy\.2026-12-21\.1\.js \S+\/assets\/analytics-consent\.js; style-src 'sha256-.*img-src 'self'; font-src 'none'; connect-src 'self' https:\/\/basket\.databuddy\.cc; .*frame-ancestors 'none'/,
  "x-content-type-options": /^nosniff$/,
  "referrer-policy": /^strict-origin-when-cross-origin$/,
  "permissions-policy": /camera=\(\)/,
  "x-frame-options": /^DENY$/,
};

for (const p of PAGES) {
  test(`${p}: 200, HTML UTF-8, cabeceras de seguridad y caché que revalida`, async () => {
    const r = await get(p);
    assert.equal(r.status, 200);
    assert.match(r.headers.get("content-type"), /^text\/html;\s*charset=utf-8$/i);
    for (const [h, re] of Object.entries(REQUIRED)) assert.match(r.headers.get(h) ?? "", re, h);
    assert.equal(r.headers.get("cache-control"), "public, max-age=0, must-revalidate");
  });
}

const ON = { skip: ANALYTICS_ENABLED ? false : "analítica apagada" };

test("analítica apagada: sin cargador ni DataBuddy en el HTML ni en la CSP", { skip: ANALYTICS_ENABLED ? "analítica encendida" : false }, async () => {
  for (const p of [...PAGES, "/ayuda", "/en/help", "/ayuda/enviada", "/en/help/sent", "/no-existe", "/llms.txt"]) {
    const r = await get(p);
    assert.doesNotMatch(r.headers.get("content-security-policy"), /databuddy|analytics-consent/, p);
    assert.doesNotMatch(await r.text(), /databuddy|analytics-consent/i, p);
  }
  assert.equal((await get("/assets/analytics-consent.js")).status, 404);
});

test("CSP del cargador derivada del origen de la petición (una sola entrada, sin 'self' ni comodines)", ON, async () => {
  const r = await get("/");
  const csp = r.headers.get("content-security-policy");
  const scriptSrc = csp.match(/script-src ([^;]+);/)[1];
  assert.equal(
    scriptSrc,
    `https://cdn.databuddy.cc/databuddy.2026-12-21.1.js ${BASE}/assets/analytics-consent.js`,
  );
});

test("HTML por defecto: solo el cargador propio, sin etiqueta de DataBuddy", ON, async () => {
  for (const p of PAGES) {
    const html = await (await get(p)).text();
    assert.ok(html.includes('<script src="/assets/analytics-consent.js" defer></script>'), p);
    assert.doesNotMatch(html, /<script[^>]+databuddy/i, p);
  }
  const loader = await get("/assets/analytics-consent.js");
  assert.equal(loader.status, 200);
  assert.match(loader.headers.get("content-type"), /javascript/);
});

test("normalización de URL con 301", async () => {
  for (const [from, to] of [["/index.html", "/"], ["/para-it.html", "/para-it"], ["/en", "/en/"], ["/en/for-it/", "/en/for-it"]]) {
    const r = await get(from);
    assert.equal(r.status, 301, from);
    assert.equal(new URL(r.headers.get("location"), BASE).pathname, to, from);
  }
});

// fetch() no deja cambiar Host: se usa node:http. Solo en local (wrangler dev con
// --infer-origin-from-routes=false, para que el worker vea el Host de la petición y no el de
// la ruta del dominio propio).
const getWithHost = (host, path) => new Promise((resolve, reject) => {
  const u = new URL(BASE + path);
  http.get({ host: u.hostname, port: u.port, path: u.pathname + u.search, headers: { Host: host } },
    (res) => { res.resume(); resolve(res); }).on("error", reject);
});
const ONLY_LOCAL = { skip: LOCAL ? false : "solo comprobable en local con Host" };
const CANONICAL = "shareon.securecontacts.app";
// workers_dev está desactivado; el worker manda cualquier *.workers.dev al dominio propio.
const WORKERS_DEV = "shareon-web.ejemplo.workers.dev";

test("http:// redirige a https:// con 301", ONLY_LOCAL, async () => {
  // wrangler dev reescribe el esquema de Location al suyo (http) cuando el host coincide con el
  // de la petición, así que aquí se comprueba el 301, el host y la ruta; el esquema https lo
  // cubren las pruebas unitarias del worker.
  const r = await getWithHost(CANONICAL, "/para-it?x=1");
  assert.equal(r.statusCode, 301);
  const loc = new URL(r.headers.location);
  assert.equal(loc.host, CANONICAL);
  assert.equal(loc.pathname + loc.search, "/para-it?x=1");
});

test("*.workers.dev redirige con 301 al dominio propio (misma ruta y query)", ONLY_LOCAL, async () => {
  for (const path of ["/", "/para-it?x=1&y=2", "/en/for-it", "/no-existe", "/googlea261a31bdc968f89.html"]) {
    const r = await getWithHost(WORKERS_DEV, path);
    assert.equal(r.statusCode, 301, path);
    assert.equal(r.headers.location, `https://${CANONICAL}${path}`, path);
    assert.equal(r.headers["x-robots-tag"], "noindex", path);
  }
});

test("fuera de local: el dominio propio no lleva X-Robots-Tag", { skip: LOCAL ? "solo con BASE_URL remota" : false }, async () => {
  const r = await get("/");
  const host = new URL(BASE).hostname;
  assert.equal(r.headers.get("x-robots-tag"), host === CANONICAL ? null : "noindex");
});

test("ruta desconocida: 404 con la página 404 y cabeceras", async () => {
  const r = await get("/no-existe", { headers: { "Sec-Fetch-Mode": "navigate", Accept: "text/html" } });
  assert.equal(r.status, 404);
  assert.match(r.headers.get("content-type"), /^text\/html;\s*charset=utf-8$/i);
  assert.match(await r.text(), /<h1>Página no encontrada<\/h1>/);
  assert.equal(r.headers.get("x-content-type-options"), "nosniff");
  assert.match(r.headers.get("content-security-policy"), /frame-ancestors 'none'/);
});

test("assets con hash: immutable; ficheros fijos: 1 h y charset=utf-8 en texto/XML", async () => {
  const home = await (await get("/")).text();
  const img = home.match(/\/assets\/[a-z0-9-]+-[0-9a-f]{8}\.(?:webp|jpg)/)[0];
  let r = await get(img);
  assert.equal(r.status, 200);
  assert.equal(r.headers.get("cache-control"), "public, max-age=31536000, immutable");
  for (const p of ["/favicon.ico", "/robots.txt", "/sitemap.xml", "/llms.txt", "/.well-known/security.txt", "/apple-touch-icon.png", "/icon-192.png"]) {
    r = await get(p);
    assert.equal(r.status, 200, p);
    assert.equal(r.headers.get("cache-control"), "public, max-age=3600, must-revalidate", p);
    if (/\.(txt|xml)$/.test(p)) {
      assert.match(r.headers.get("content-type"), /;\s*charset=utf-8$/i, p);
    }
  }
});

test("verificación de Google: 200 sin redirección, cuerpo exacto y text/html", async () => {
  const r = await get("/googlea261a31bdc968f89.html");
  assert.equal(r.status, 200);
  assert.equal(r.headers.get("content-type"), "text/html; charset=utf-8");
  assert.equal(await r.text(), "google-site-verification: googlea261a31bdc968f89.html");
});

test("POST: 405", async () => {
  const r = await get("/", { method: "POST" });
  assert.equal(r.status, 405);
});

test("rastreo: todos los enlaces y recursos internos responden 200 sin redirección", async () => {
  const seen = new Map();
  const queue = ["/", "/en/", "/404.html"];
  const checked = [];
  while (queue.length) {
    const path = queue.shift();
    if (seen.has(path)) continue;
    const r = await get(path);
    seen.set(path, r.status);
    checked.push(`${r.status} ${path}`);
    if (!(r.headers.get("content-type") ?? "").startsWith("text/html")) continue;
    const html = await r.text();
    for (const m of html.matchAll(/\s(?:href|src)="(\/[^"#]*)/g)) if (!seen.has(m[1])) queue.push(m[1]);
    for (const m of html.matchAll(/\ssrcset="([^"]+)"/g))
      for (const part of m[1].split(",")) queue.push(part.trim().split(/\s+/)[0]);
  }
  // /404.html redirige (301) a /404 por html_handling; el resto debe dar 200.
  const bad = [...seen].filter(([p, s]) => s !== 200 && p !== "/404.html");
  console.log(`Enlaces internos comprobados: ${seen.size}`);
  for (const line of checked.sort()) console.log(`  ${line}`);
  assert.deepEqual(bad, []);
});
