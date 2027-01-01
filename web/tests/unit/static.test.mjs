// Comprobaciones del HTML generado en public/ (SEO, accesibilidad básica, enlaces).
// No necesita servidor. Ejecutar: npm test (después de npm run build).
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync, readdirSync, existsSync } from "node:fs";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { createHash } from "node:crypto";
import vm from "node:vm";
import { ORIGIN, CONTACT_URL, PLAY_URL, PLAY_PRICE, VERSION, ANALYTICS_ENABLED } from "../../site.config.mjs";
import { HELP_SENDER } from "../../src/help-form.js";
import { STYLE_HASHES } from "../../src/csp-hashes.js";
import { CONTROLLER_NAME, CONTROLLER_PLACEHOLDER } from "../../content/controller.mjs";
import { esc } from "../../content/helpers.mjs";
import { buildMode } from "../../scripts/publish-guard.mjs";

const pub = join(dirname(fileURLToPath(import.meta.url)), "..", "..", "public");
function* walk(dir) {
  for (const e of readdirSync(dir, { withFileTypes: true })) {
    const p = join(dir, e.name);
    if (e.isDirectory()) yield* walk(p);
    else yield p;
  }
}
const files = [...walk(pub)];
const html = files.filter((f) => f.endsWith(".html"));
const urlPath = (f) => {
  const rel = "/" + f.slice(pub.length + 1);
  if (rel.endsWith("/index.html")) return rel.slice(0, -"index.html".length);
  return rel.replace(/\.html$/, "");
};
const all = html.map((f) => ({ f, path: urlPath(f), src: readFileSync(f, "utf8") }));
// Indexables: todo salvo la 404 y las confirmaciones del formulario (noindex).
const NOINDEX = /<meta name="robots" content="noindex">/;
const pages = all.filter((p) => !NOINDEX.test(p.src));
const CONSENT_LOADER = '<script src="/assets/analytics-consent.js" defer></script>';
const NO_ANALYTICS_PATHS = new Set(["/ayuda", "/ayuda/enviada", "/en/help", "/en/help/sent"]);
const ON = { skip: ANALYTICS_ENABLED ? false : "analítica apagada: lo cubre analytics-switch.test.mjs" };
const OFF = { skip: ANALYTICS_ENABLED ? "analítica encendida" : false };
const DATABUDDY_SCRIPT_URL = "https://cdn.databuddy.cc/databuddy.2026-12-21.1.js";
const DATABUDDY_ATTRS = [
  ["src", "https://cdn.databuddy.cc/databuddy.2026-12-21.1.js"],
  ["data-client-id", "aeead2ab-06a6-4ca5-a16c-226bef28ccd9"],
  ["data-track-web-vitals", "true"],
  ["data-track-outgoing-links", "true"],
  ["data-track-interactions", "false"],
  ["data-strip-params", '["gclid","gbraid","wbraid","fbclid","msclkid","ttclid","twclid","li_fat_id"]'],
  ["integrity", "sha384-tR1a/zcwFG74P3ZAHCfx/BBSfiv39wKl6l8JUQQctHRhGnjv/wL54ympEh+3TrIN"],
  ["crossorigin", "anonymous"],
  ["async", ""],
];
const DATABUDDY_PRIVACY = "https://www.databuddy.cc/privacy";
const DATABUDDY_DATA_POLICY = "https://www.databuddy.cc/data-policy";
// Enlaces externos permitidos, todos en Privacidad: política de DataBuddy, aviso de Turnstile y
// guía de la AEPD para presentar una reclamación (FAQ-1301).
const AEPD_FAQ_1301 =
  "https://www.aepd.es/preguntas-frecuentes/13-reclamaciones/FAQ-1301-como-puedo-interponer-una-reclamacion-si-han-vulnerado-mis-datos-de-caracter-personal";
const EXTERNAL_OK = new Set([
  PLAY_URL,
  DATABUDDY_PRIVACY,
  DATABUDDY_DATA_POLICY,
  "https://www.cloudflare.com/turnstile-privacy-policy/",
  AEPD_FAQ_1301,
]);
const attr = (src, re) => [...src.matchAll(re)].map((m) => m[1]);
const ids = (src) => new Set(attr(src, /\sid="([^"]+)"/g));

test("hay 16 páginas indexables (8 ES + 8 EN), una 404 y dos confirmaciones noindex", () => {
  assert.equal(pages.length, 16);
  assert.ok(existsSync(join(pub, "404.html")));
  assert.deepEqual(all.filter((p) => NOINDEX.test(p.src)).map((p) => p.path).sort(), ["/404", "/ayuda/enviada", "/en/help/sent"]);
});

test("cargador propio de consentimiento: copia exacta y atributos fijados con SRI", ON, () => {
  const loader = readFileSync(join(pub, "assets", "analytics-consent.js"), "utf8");
  assert.equal(loader, readFileSync(join(dirname(fileURLToPath(import.meta.url)), "..", "..", "src", "analytics-consent.js"), "utf8"));
  const attrs = vm.runInNewContext(loader.match(/var SCRIPT_ATTRS = (\[[\s\S]*?\]);\n/)[1]);
  assert.equal(JSON.stringify(attrs), JSON.stringify(DATABUDDY_ATTRS), "atributos exactos del tag en el cargador");
  assert.doesNotMatch(loader, /\.innerHTML\s*=/);
  assert.match(loader, /document\.createElement\("script"\)/);
  assert.ok(loader.includes("shareon_analytics_consent"));
});

test("analítica apagada: nada de DataBuddy, cargador ni aviso en public/ (ADR-146)", OFF, () => {
  assert.ok(!existsSync(join(pub, "assets", "analytics-consent.js")));
  for (const f of files) assert.doesNotMatch(readFileSync(f, "latin1"), /databuddy|analytics-consent|shareon_analytics/i, f);
  assert.match(page("/privacidad"), /<h2>Esta web<\/h2>\n<p>Esta web no usa cookies propias, analítica ni fuentes de terceros\./);
  assert.match(page("/en/privacy"), /<h2>This website<\/h2>\n<p>This website uses no cookies of its own, analytics or third-party fonts\./);
  const llms = readFileSync(join(pub, "llms.txt"), "utf8");
  assert.match(llms, /Esta web \/ This website: no usa analítica .* uses no analytics/);
});

for (const { path, src } of all) {
  test(`${path}: lang, un solo h1, title, description, sin DataBuddy en el HTML por defecto`, () => {
    assert.match(src, /^<!DOCTYPE html>\n<html lang="(es|en)">/);
    assert.equal((src.match(/<h1[\s>]/g) ?? []).length, 1);
    assert.match(src, /<title>[^<]{10,}<\/title>/);
    const desc = src.match(/<meta name="description" content="([^"]+)">/);
    assert.ok(desc, "falta meta description");
    assert.ok(desc[1].length >= 70 && desc[1].length <= 170 || path.startsWith("/404"), `description de ${desc[1].length} caracteres`);
    assert.match(src, /<a class="skip" href="#contenido">/);
    assert.match(src, /<main id="contenido"/);
    // Ninguna etiqueta <script> de DataBuddy en el HTML; solo el cargador propio en páginas no de ayuda.
    assert.doesNotMatch(src, /<script[^>]+databuddy/i);
    assert.equal((src.match(/<script[^>]+src=/g) ?? []).length, !ANALYTICS_ENABLED || NO_ANALYTICS_PATHS.has(path) ? 0 : 1, "scripts externos");
    const head = src.slice(0, src.indexOf("</head>"));
    if (!ANALYTICS_ENABLED || NO_ANALYTICS_PATHS.has(path)) assert.doesNotMatch(head, /analytics-consent\.js/, "sin cargador");
    else assert.ok(head.includes(CONSENT_LOADER), "cargador propio en <head>");
    assert.doesNotMatch(src, /data-track-errors|session-replay|data-identify/);
    assert.doesNotMatch(src, /<link[^>]+rel="stylesheet"/);
    for (const s of attr(src, /\ssrc(?:set)?="([^"]+)"/g)) assert.match(s, /^\//, `recurso no local: ${s}`);
    // Todas las <img> con alt, width y height.
    for (const img of src.match(/<img\b[^>]*>/g) ?? []) {
      assert.match(img, /\salt="[^"]*"/, img);
      assert.match(img, /\swidth="\d+"/, img);
      assert.match(img, /\sheight="\d+"/, img);
    }
    // El <style> en línea está en la CSP.
    for (const m of src.matchAll(/<style>([\s\S]*?)<\/style>/g)) {
      const h = `'sha256-${createHash("sha256").update(m[1]).digest("base64")}'`;
      assert.ok(STYLE_HASHES.includes(h), "hash de estilo desactualizado: npm run build");
    }
  });
}

for (const { path, src } of pages) {
  test(`${path}: canonical, hreflang es/en/x-default, Open Graph, Twitter y JSON-LD`, () => {
    assert.ok(src.includes(`<link rel="canonical" href="${ORIGIN}${path}">`), "canonical");
    for (const h of ["es", "en", "x-default"]) assert.match(src, new RegExp(`<link rel="alternate" hreflang="${h}" href="${ORIGIN}/`));
    assert.ok(src.includes(`<link rel="alternate" hreflang="${path.startsWith("/en/") ? "en" : "es"}" href="${ORIGIN}${path}">`), "hreflang propio");
    for (const p of ["og:title", "og:description", "og:url", "og:image", "og:locale"]) assert.match(src, new RegExp(`<meta property="${p}" content="[^"]+">`));
    assert.match(src, /<meta property="og:image:width" content="1200">/);
    assert.match(src, /<meta property="og:image:height" content="630">/);
    assert.match(src, /<meta name="twitter:card" content="summary_large_image">/);
    const ld = JSON.parse(src.match(/<script type="application\/ld\+json">([\s\S]*?)<\/script>/)[1]);
    const types = ld["@graph"].map((n) => n["@type"]);
    for (const t of ["Organization", "WebSite", "SoftwareApplication", "WebPage"]) assert.ok(types.includes(t), t);
    const app = ld["@graph"].find((n) => n["@type"] === "SoftwareApplication");
    assert.equal(app.operatingSystem, "Android");
    assert.equal(app.applicationCategory, "BusinessApplication");
    assert.equal(app.installUrl, PLAY_URL);
    assert.equal(app.sameAs, PLAY_URL);
    // Único precio admitido: el 0 que publica la ficha de Google Play.
    assert.deepEqual(app.offers, { "@type": "Offer", price: "0", priceCurrency: PLAY_PRICE.currency, url: PLAY_URL });
    for (const k of ["aggregateRating", "review", "price"]) assert.ok(!(k in app), `sin ${k}`);
    const hasFaq = /<dl class="faq">/.test(src);
    assert.equal(types.includes("FAQPage"), hasFaq, "FAQPage solo donde hay FAQ visible");
  });
}

test("la imagen OG existe y mide 1200x630", () => {
  const og = files.find((f) => /\/assets\/og-[0-9a-f]{8}\.jpg$/.test(f));
  assert.ok(og);
  const b = readFileSync(og);
  // Busca el marcador SOF0/SOF2 del JPEG para leer alto y ancho.
  let i = 2;
  while (i < b.length) {
    const marker = b[i + 1];
    const len = b.readUInt16BE(i + 2);
    if (marker === 0xc0 || marker === 0xc2) {
      assert.equal(b.readUInt16BE(i + 5), 630);
      assert.equal(b.readUInt16BE(i + 7), 1200);
      return;
    }
    i += 2 + len;
  }
  assert.fail("no se encontró SOF");
});

test("enlaces internos y anclas: todos resuelven sin redirección", () => {
  const known = new Map(all.map((p) => [p.path, p.src]));
  const broken = [];
  for (const { path, src } of all) {
    for (const href of attr(src, /\shref="([^"]+)"/g)) {
      if (/^(https?:|mailto:)/.test(href)) {
        if (href.startsWith("http") && !href.startsWith(ORIGIN) && !EXTERNAL_OK.has(href)) broken.push(`${path} -> ${href} (externo no esperado)`);
        continue;
      }
      const [p, frag] = href.replace(/\?[^#]*/, "").split("#");
      const target = p === "" ? path : p;
      if (known.has(target)) {
        if (frag && !ids(known.get(target)).has(frag)) broken.push(`${path} -> ${href} (ancla)`);
      } else if (!existsSync(join(pub, target))) broken.push(`${path} -> ${href}`);
    }
  }
  assert.deepEqual(broken, []);
});

test("sitemap.xml lista las 16 páginas con alternates y no las confirmaciones", () => {
  const sm = readFileSync(join(pub, "sitemap.xml"), "utf8");
  for (const { path } of pages) assert.ok(sm.includes(`<loc>${ORIGIN}${path}</loc>`), path);
  assert.equal((sm.match(/<loc>/g) ?? []).length, 16);
  assert.equal((sm.match(/hreflang="x-default"/g) ?? []).length, 16);
  assert.match(sm, /<xhtml:link rel="alternate" hreflang="en" href="https:\/\/shareon\.securecontacts\.app\/en\/help"\/>/);
  assert.doesNotMatch(sm, /enviada|help\/sent/);
});

test("robots.txt, llms.txt y security.txt", () => {
  assert.match(readFileSync(join(pub, "robots.txt"), "utf8"), new RegExp(`Sitemap: ${ORIGIN}/sitemap.xml`));
  assert.match(readFileSync(join(pub, "llms.txt"), "utf8"), /^# ShareOn\n\n> /);
  const sec = readFileSync(join(pub, ".well-known", "security.txt"), "utf8");
  assert.match(sec, /^Contact: https:\/\//m);
  const exp = new Date(sec.match(/^Expires: (.+)$/m)[1]);
  assert.ok(exp > new Date() && exp - new Date() < 366 * 864e5, "Expires en menos de un año");
  assert.ok(existsSync(join(pub, "favicon.ico")));
});

test("sin precios (salvo la oferta 0 de JSON-LD), valoraciones ni versión Premium", () => {
  for (const { path, src: full } of all) {
    const src = full.replace(/"offers":\{[^}]*\}/, "");
    assert.doesNotMatch(src, /\bpremium\b|€|\$\d|\bprecios?\b|\bprices?\b|\bratings?\b|aggregateRating|valoraci/i, path);
  }
});

// La web no muestra ninguna dirección de correo; el contacto es el
// formulario de ayuda. El remitente interno del formulario (HELP_SENDER) no se publica.
const EMAIL_RE = /[\w.!#$%&'*+/=?^`{|}~-]+@[\w-]+(?:\.[\w-]+)+/g;
const publicTextFiles = files.filter((f) => /\.(html|txt|xml)$/.test(f));

test("ninguna dirección de correo en lo publicado (HTML, llms.txt, security.txt, sitemap)", () => {
  assert.ok(publicTextFiles.length > all.length);
  for (const f of publicTextFiles) {
    const src = readFileSync(f, "utf8");
    assert.deepEqual(src.match(EMAIL_RE) ?? [], [], f);
    assert.doesNotMatch(src, /mailto:/i, f);
  }
  // Ni siquiera el remitente interno del formulario.
  for (const { path, src } of all) assert.ok(!src.includes(HELP_SENDER), path);
});

test("ShareOn 1.4.0 en Producción de Google Play: CTA, JSON-LD y sin restos de la Alpha", () => {
  assert.equal(VERSION, "1.4.0");
  for (const path of ["/", "/en/"]) {
    const src = all.find((x) => x.path === path).src;
    assert.ok(src.includes(`class="btn" href="${PLAY_URL}"`), path);
    assert.ok(src.includes("1.4.0"), path);
  }
  for (const { path, src } of all) {
    const ld = src.match(/"softwareVersion":"([^"]+)"/);
    if (ld) assert.equal(ld[1], "1.4.0", path);
  }
  for (const f of publicTextFiles) {
    assert.doesNotMatch(readFileSync(f, "utf8"), /\balpha\b|prueba cerrada|closed test|canales de prueba|testing tracks/i, f);
  }
});

test("sin menciones a Dropbox, Google Drive, OneDrive ni Box en lo publicado (ADR-146)", () => {
  const FORBIDDEN_CLOUDS = /\b(?:dropbox|google\s+drive|onedrive|box)\b/i;
  for (const f of publicTextFiles) {
    const src = readFileSync(f, "utf8");
    // En CSS puede aparecer box-sizing/box-shadow: comprobamos solo fuera de <style>.
    const visible = f.endsWith(".html") ? src.replace(/<style>[\s\S]*?<\/style>/g, "") : src;
    assert.doesNotMatch(visible, FORBIDDEN_CLOUDS, f);
    assert.doesNotMatch(visible, /oauth_(?:dropbox|onedrive|box)/i, f);
  }
});

test("avisa del proveedor externo configurado por MDM: tokens guardados y destino de los archivos (ADR-146)", () => {
  for (const path of ["/privacidad", "/para-it", "/"]) assert.match(page(path), /proveedor(?:es)? externos?/i, path);
  for (const path of ["/en/privacy", "/en/for-it", "/en/"]) assert.match(page(path), /external providers?/i, path);
  assert.match(page("/privacidad"), /proveedor externo configurado por tu organización, los tokens/);
  assert.match(page("/en/privacy"), /external provider set up by your organisation, that account(?:'|&#39;)s tokens/);
});

test("cambios/changelog: una sola versión en Producción, y es VERSION", () => {
  for (const [path, anterior] of [["/cambios", "Versión anterior."], ["/en/changelog", "Previous version."]]) {
    const src = page(path);
    const entries = [...src.matchAll(/<h2 id="v([\d-]+)">[\d.]+<\/h2>\s*<p class="muted">([^<]*)<\/p>/g)].map(
      ([, id, label]) => ({ version: id.replaceAll("-", "."), label }),
    );
    assert.ok(entries.length >= 4, path);
    const production = entries.filter((e) => /en Producción de Google Play|in Production on Google Play/i.test(e.label));
    assert.deepEqual(production.map((e) => e.version), [VERSION], path);
    assert.equal(entries.find((e) => e.version === "1.3.1")?.label, anterior, path);
    assert.equal(entries.find((e) => e.version === "1.3.0")?.label, anterior, path);
  }
});

test("guía de IT: aviso de transferencias ya iniciadas en WebDAVS y S3 (ADR-44), en los dos idiomas", () => {
  assert.match(all.find((x) => x.path === "/para-it").src, /En WebDAVS y S3, una transferencia ya iniciada puede terminar\./);
  assert.match(all.find((x) => x.path === "/en/for-it").src, /With WebDAVS and S3, a transfer already in progress may finish\./);
});

test("CA propias: solo en conexiones gestionadas sin cambios; las personales se rechazan (1.3.0)", () => {
  const src = (p) => all.find((x) => x.path === p).src;
  assert.match(src("/seguridad"), /solo se admiten en las conexiones gestionadas que conservan el protocolo, el servidor y el puerto originales/);
  assert.match(src("/en/security"), /only accepted on managed connections that keep their original protocol, server and port/);
  assert.match(src("/protocolos"), /una conexión personal con CA propia se rechaza/);
  assert.match(src("/en/protocols"), /a personal connection with a private CA is rejected/);
  for (const { path, src: html } of all) {
    assert.doesNotMatch(html, /CA del sistema y las instaladas|system CAs and those installed/, path);
  }
});

test("contacto: security.txt lleva al formulario de ayuda", () => {
  assert.equal(CONTACT_URL, `${ORIGIN}/ayuda`);
  assert.match(readFileSync(join(pub, ".well-known", "security.txt"), "utf8"), new RegExp(`^Contact: ${CONTACT_URL}$`, "m"));
  for (const { path, src } of all) assert.doesNotMatch(src, /shareon\.invalid|@shareon\.app|shareon-privacy\.vercel\.app|workers\.dev/, path);
});

test("la verificación de Google no está en public/ ni en el sitemap", () => {
  assert.ok(!existsSync(join(pub, "googlea261a31bdc968f89.html")));
  assert.doesNotMatch(readFileSync(join(pub, "sitemap.xml"), "utf8"), /google/);
});

// ---------- Formulario de ayuda ----------
const page = (p) => all.find((x) => x.path === p).src;

test("/ayuda y /en/help: formulario POST al propio path, sin widget en el estático (lo pone el worker)", () => {
  for (const [p, other] of [["/ayuda", "/en/help"], ["/en/help", "/ayuda"]]) {
    const src = page(p);
    assert.match(src, new RegExp(`<form class="help-form" method="post" action="${p}" accept-charset="utf-8">`));
    assert.equal((src.match(/<!-- help-form -->/g) ?? []).length, 1);
    assert.equal((src.match(/<!-- \/help-form -->/g) ?? []).length, 1);
    assert.match(src, /<!-- turnstile -->/);
    assert.doesNotMatch(src, /analytics-consent\.js|<script[^>]+databuddy/i);
    assert.equal((src.match(/<script[^>]+src=/g) ?? []).length, 0);
    assert.ok(src.includes(`<link rel="alternate" hreflang="${other.startsWith("/en") ? "en" : "es"}" href="${ORIGIN}${other}">`));
  }
});

test("confirmaciones: noindex, sin canonical, enlazan a la otra lengua y no prometen plazos", () => {
  for (const [p, other, re] of [["/ayuda/enviada", "/en/help/sent", /no ofrece un servicio de soporte formal ni plazos/], ["/en/help/sent", "/ayuda/enviada", /does not offer a formal support service or response times/]]) {
    const src = page(p);
    assert.match(src, NOINDEX);
    assert.doesNotMatch(src, /rel="canonical"/);
    assert.match(src, new RegExp(`<div class="lang"><a href="${other}"`));
    assert.match(src, re);
    assert.doesNotMatch(src, /\b(24|48|72) ?h|horas|hours|días hábiles|business days/i);
  }
});

test("portada y pie: la ayuda enlaza al formulario, no a un mailto de soporte", () => {
  assert.match(page("/"), /<h2 id="ayuda">Ayuda<\/h2>[\s\S]*?<a href="\/ayuda">formulario de ayuda<\/a>/);
  assert.match(page("/en/"), /<h2 id="help">Help<\/h2>[\s\S]*?<a href="\/en\/help">help form<\/a>/);
  for (const { path, src } of all) {
    const foot = src.slice(src.indexOf('<footer class="site-foot">'));
    assert.match(foot, path.startsWith("/en/") ? /<a href="\/en\/help">help form<\/a>/ : /<a href="\/ayuda">formulario de ayuda<\/a>/, path);
    assert.doesNotMatch(src, /mailto:[^"]*\?subject=[^"]*(ayuda|soporte|support|help)/i, path);
  }
});

test("privacidad ES/EN: sección del formulario con datos, finalidad, envío por correo, Turnstile y conservación", () => {
  const es = page("/privacidad");
  const en = page("/en/privacy");
  assert.match(es, /<h2 id="formulario-ayuda">Formulario de ayuda<\/h2>/);
  assert.match(en, /<h2 id="help-form">Help form<\/h2>/);
  for (const re of [/nombre \(opcional\)/, /correo electrónico[^<]*al equipo de ShareOn/, /Cloudflare Turnstile/, /el tiempo necesario para atender la consulta/]) assert.match(es, re);
  for (const re of [/name \(optional\)/, /by email[^<]*to the ShareOn team/, /Cloudflare Turnstile/, /as long as needed to handle your request/]) assert.match(en, re);
});

test("privacidad ES/EN: consentimiento previo, GPC, almacenamiento, alcance, IP, encargado, retención y retirada", ON, () => {
  const es = page("/privacidad");
  const en = page("/en/privacy");
  for (const src of [es, en]) {
    assert.doesNotMatch(src, /Esta web no usa cookies propias|uses no cookies of its own/);
    assert.doesNotMatch(src, /hola@securecontacts\.app/i);
    assert.doesNotMatch(src, /interés legítimo|legitimate interest/i);
    assert.ok(src.includes(DATABUDDY_PRIVACY), "enlace a la política de privacidad de DataBuddy");
    assert.ok(src.includes(DATABUDDY_DATA_POLICY), "enlace a la política de datos de DataBuddy");
    for (const s of [
      DATABUDDY_SCRIPT_URL,
      "https://basket.databuddy.cc",
      "shareon_analytics_consent",
      'databuddy_opt_out="true"',
      'databuddy_disabled="true"',
      "localStorage",
      "sessionStorage",
      "Global Privacy Control",
      "data-track-interactions=\"false\"",
      "data-strip-params",
      "utm_*",
      "did_session",
      "gclid",
      "gbraid",
      "wbraid",
      "fbclid",
      "msclkid",
      "ttclid",
      "twclid",
      "li_fat_id",
      "Cloudflare Turnstile",
      "Axiom",
      "Cloudflare",
      "Bunny.net",
    ]) assert.ok(src.includes(s), s);
  }
  assert.match(es, /<a href="\/ayuda">formulario de ayuda<\/a>/);
  assert.match(en, /<a href="\/en\/help">help form<\/a>/);
  for (const re of [
    /La app Android sigue sin SDK de analítica, publicidad ni informes de fallos/,
    /desactivada por defecto/,
    /base jurídica del tratamiento es tu <strong>consentimiento<\/strong> \(art\. 6\.1\.a RGPD\)/,
    /retirarlo en cualquier momento con el botón permanente/,
    /Si Global Privacy Control \(GPC\) está activo en tu navegador, el script no se carga en ningún caso/,
    /clave <code>shareon_analytics_consent<\/code> con el valor <code>accept<\/code> o <code>reject<\/code>/,
    /Al rechazar o retirar el consentimiento, además de <code>shareon_analytics_consent<\/code>, quedan en el navegador las marcas <code>databuddy_opt_out="true"<\/code> y <code>databuddy_disabled="true"<\/code>.*y se borran <code>did<\/code> y las claves <code>did_\*<\/code> de <code>localStorage<\/code> y <code>sessionStorage<\/code>/,
    /visitor ID aleatorio en <code>localStorage<\/code> \(clave <code>did<\/code>\) y un session ID en <code>sessionStorage<\/code> \(clave <code>did_session<\/code>\)/,
    /hash con una sal que rota cada día al identificador de visitante, no al de sesión/,
    /página, título, referente, idioma, zona horaria, tamaño de ventana, tiempo en página y desplazamiento, enlaces salientes \(incluido el texto\), Web Vitals y parámetros de atribución <code>utm_\*<\/code>, que sí se envían como propiedades/,
    /Con <code>data-strip-params<\/code> se eliminan únicamente los ocho identificadores de clic publicitario.*con <code>data-track-interactions="false"<\/code> no se recogen clics de rabia ni muertos ni formularios abandonados/,
    /La dirección IP se usa para la entrega de las solicitudes, comprobaciones de seguridad y una ubicación aproximada.*y no se guarda en los registros normales de analítica/,
    /DataBuddy actúa como encargado del tratamiento y conserva la mayoría de los datos indefinidamente mientras la cuenta esté activa/,
    /Axiom en EE\. UU\. para registros de solicitudes y Cloudflare y Bunny\.net con red global/,
    /envía a DataBuddy una última notificación de exclusión con el identificador y no suprime los datos ya recogidos en sus servidores/,
  ]) assert.match(es, re);
  for (const re of [
    /The Android app still has no analytics, advertising or crash-reporting SDK/,
    /disabled by default/,
    /legal basis for processing is your <strong>consent<\/strong> \(Art\. 6\.1\.a GDPR\)/,
    /withdraw it at any time with the permanent/,
    /If Global Privacy Control \(GPC\) is active in your browser, the script is never loaded/,
    /key <code>shareon_analytics_consent<\/code> in <code>localStorage<\/code> with the value <code>accept<\/code> or <code>reject<\/code>/,
    /When you reject or withdraw consent, in addition to <code>shareon_analytics_consent<\/code>, the browser keeps the marks <code>databuddy_opt_out="true"<\/code> and <code>databuddy_disabled="true"<\/code>.*and <code>did<\/code> and the <code>did_\*<\/code> keys are cleared from <code>localStorage<\/code> and <code>sessionStorage<\/code>/,
    /random visitor ID in <code>localStorage<\/code> \(key <code>did<\/code>\) and a session ID in <code>sessionStorage<\/code> \(key <code>did_session<\/code>\)/,
    /a hash with a daily rotating salt is applied to the visitor identifier, not to the session identifier/,
    /page, title, referrer, language, timezone, viewport size, time on page and scrolling, outgoing links \(including link text\), Web Vitals, and <code>utm_\*<\/code> attribution parameters, which are sent as properties/,
    /<code>data-strip-params<\/code> removes only the eight ad-click identifiers.*<code>data-track-interactions="false"<\/code> turns off rage and dead clicks and abandoned forms/,
    /The IP address is used for request delivery, security checks and an approximate location.*and is not stored in standard analytics event records/,
    /DataBuddy acts as a processor and keeps most data indefinitely while the account is active/,
    /Axiom in the United States for request logs and Cloudflare and Bunny\.net on a global network/,
    /sends a final opt-out notification with the identifier to DataBuddy and does not delete data already collected on its servers/,
  ]) assert.match(en, re);
});

test("privacidad ES/EN: reclamación ante una autoridad de control, con la guía FAQ-1301 de la AEPD y sin correo", () => {
  const es = page("/privacidad");
  const en = page("/en/privacy");
  assert.match(es, /<h2 id="reclamaciones">Reclamaciones<\/h2>/);
  assert.match(en, /<h2 id="complaints">Complaints<\/h2>/);
  assert.ok(es.includes(
    "<p>Si consideras que el tratamiento de tus datos personales infringe el RGPD, puedes presentar una reclamación ante una autoridad de control, sin perjuicio de cualquier otro recurso. En particular, puedes acudir a la del Estado miembro donde resides habitualmente, donde trabajas o donde se haya producido la presunta infracción. " +
      `Si corresponde acudir a la Agencia Española de Protección de Datos (AEPD), consulta su <a href="${AEPD_FAQ_1301}">guía para presentar una reclamación</a>.</p>`,
  ));
  assert.ok(en.includes(
    "<p>If you believe that the processing of your personal data infringes the GDPR, you can lodge a complaint with a supervisory authority, without prejudice to any other remedy. In particular, you can contact the authority in the Member State where you usually live, where you work, or where the alleged infringement took place. " +
      `If the Spanish Data Protection Agency (AEPD) is the relevant authority, see its <a href="${AEPD_FAQ_1301}" hreflang="es">guide to lodging a complaint</a> (in Spanish).</p>`,
  ));
  // Fecha de modificación del aviso en el JSON-LD y en el sitemap.
  const sitemap = readFileSync(join(pub, "sitemap.xml"), "utf8");
  for (const [p, src] of [["/privacidad", es], ["/en/privacy", en]]) {
    assert.match(src, /"dateModified":"2026-12-29"/);
    assert.ok(sitemap.includes(`<loc>${ORIGIN}${p}</loc>\n    <lastmod>2026-12-29</lastmod>`), p);
  }
  for (const src of [es, en]) {
    assert.ok(src.includes("FAQ-1301"));
    // Ninguna @ fuera del JSON-LD (@context, @type, @id...) y del CSS (@media): ni correo ni usuario.
    const visible = src.replace(/<script type="application\/ld\+json">[\s\S]*?<\/script>|<style>[\s\S]*?<\/style>/g, "");
    assert.equal(visible.indexOf("@"), -1);
    assert.deepEqual(src.match(EMAIL_RE) ?? [], []);
    assert.doesNotMatch(src, /mailto:/i);
  }
});

test("llms.txt enlaza la ayuda, refleja 1.4.0 y tiene secciones estructuradas", () => {
  const llms = readFileSync(join(pub, "llms.txt"), "utf8");
  assert.ok(llms.includes(`(${ORIGIN}/ayuda)`));
  assert.ok(llms.includes(`(${ORIGIN}/en/help)`));
  assert.ok(llms.includes("1.4.0"));
  assert.ok(llms.includes("## Resumen / Summary"));
  assert.ok(llms.includes("## Datos clave / Key facts"));
  assert.ok(llms.includes("## Páginas / Pages"));
});

// ---------- Responsable del tratamiento (ADR-87) ----------
// El nombre figura a título personal, una sola vez por idioma y solo en «Responsable y contacto»
// de la privacidad. Mientras sea el marcador, estas pruebas solo pasan en modo borrador.
const NAME = esc(CONTROLLER_NAME);
const count = (src, s) => src.split(s).length - 1;
const section = (src, h2) => {
  const start = src.indexOf(h2);
  assert.notEqual(start, -1, h2);
  return src.slice(start, src.indexOf("<h2", start + h2.length));
};
const CONTROLLER = [
  {
    path: "/privacidad",
    h2: '<h2 id="responsable">Responsable y contacto</h2>',
    p: `<p>Responsable del tratamiento: <span data-nosnippet>${NAME}</span>, desarrollador de ShareOn, a título personal. Para consultas de privacidad o para ejercer tus derechos, usa el <a href="/ayuda">formulario de ayuda</a>.</p>`,
  },
  {
    path: "/en/privacy",
    h2: '<h2 id="controller">Controller and contact</h2>',
    p: `<p>Data controller: <span data-nosnippet>${NAME}</span>, developer of ShareOn, acting in a personal capacity. For privacy questions or to exercise your rights, use the <a href="/en/help">help form</a>.</p>`,
  },
];

test("responsable: el marcador solo se admite en modo borrador (WEB_BUILD_MODE=draft)", () => {
  if (CONTROLLER_NAME.includes(CONTROLLER_PLACEHOLDER)) {
    assert.equal(buildMode(), "draft", `CONTROLLER_NAME es el marcador ${CONTROLLER_PLACEHOLDER}: rellénalo antes de publicar`);
  }
  assert.ok(CONTROLLER_NAME.trim());
  assert.doesNotMatch(CONTROLLER_NAME, /[@<>]/);
});

test("responsable: una sola mención por idioma, en su apartado y dentro de <span data-nosnippet>", () => {
  for (const { path, h2, p } of CONTROLLER) {
    const src = page(path);
    assert.equal(count(src, NAME), 1, path);
    assert.equal(count(src, "data-nosnippet"), 1, path);
    const sec = section(src, h2);
    assert.ok(sec.includes(p), `${path}: texto del apartado`);
    assert.equal(count(sec, NAME), 1, path);
    // Fuera del <head>: ni title, ni description, ni og:/twitter:, ni JSON-LD.
    assert.ok(!src.slice(0, src.indexOf("</head>")).includes(NAME), `${path}: <head>`);
  }
});

test("responsable: texto visible, sin ocultarlo con CSS ni atributos", () => {
  for (const { path } of CONTROLLER) {
    const src = page(path);
    assert.ok(src.includes(`<span data-nosnippet>${NAME}</span>`), path);
    const css = src.match(/<style>([\s\S]*?)<\/style>/)[1];
    assert.doesNotMatch(css, /nosnippet|span\s*\{[^}]*(display\s*:\s*none|visibility|font-size\s*:\s*0|opacity\s*:\s*0)/);
  }
  assert.doesNotMatch(readFileSync(join(dirname(fileURLToPath(import.meta.url)), "..", "..", "src", "site.css"), "utf8"), /nosnippet/);
});

test("responsable: el nombre no aparece en ninguna otra página ni fichero publicado", () => {
  const allowed = new Set(CONTROLLER.map((c) => c.path));
  for (const f of publicTextFiles) {
    const src = readFileSync(f, "utf8");
    const p = f.endsWith(".html") ? urlPath(f) : f;
    const n = allowed.has(p) ? 1 : 0;
    assert.equal(count(src, NAME), n, f);
    if (NAME !== CONTROLLER_NAME) assert.equal(count(src, CONTROLLER_NAME), n, f);
    if (!allowed.has(p)) assert.doesNotMatch(src, /data-nosnippet/, f);
  }
  // En concreto: portada, formulario, llms.txt, security.txt y sitemap.
  for (const p of ["/", "/en/", "/ayuda", "/en/help"]) assert.ok(!page(p).includes(NAME), p);
  for (const f of ["llms.txt", ".well-known/security.txt", "sitemap.xml", "robots.txt"]) assert.ok(!readFileSync(join(pub, f), "utf8").includes(NAME), f);
});

test("responsable: el apartado no tiene ninguna dirección @ y conserva el enlace al formulario", () => {
  for (const { path, h2 } of CONTROLLER) {
    const sec = section(page(path), h2);
    assert.equal(sec.indexOf("@"), -1, path);
    assert.doesNotMatch(sec, /mailto:/i);
    assert.match(sec, path.startsWith("/en/") ? /<a href="\/en\/help">/ : /<a href="\/ayuda">/);
  }
});

test("/ayuda enlaza a /privacidad y /en/help a /en/privacy", () => {
  assert.match(page("/ayuda"), /<a href="\/privacidad(#[\w-]+)?">/);
  assert.match(page("/en/help"), /<a href="\/en\/privacy(#[\w-]+)?">/);
});

// ---------- Guía de NAS y respuestas directas (ADR-147) ----------
const GUIDES = [["/sincronizar-android-nas-smb", "/en/sync-android-nas-smb"], ["/en/sync-android-nas-smb", "/sincronizar-android-nas-smb"]];
const plain = (s) => s.replace(/<[^>]+>/g, " ").replace(/&quot;/g, '"').replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&amp;/g, "&").replace(/\s+/g, " ").trim();
const firstAnswer = (src) => plain(src.match(/<\/h1>\s*<p>([\s\S]*?)<\/p>/)[1]);
const wordCount = (s) => s.split(" ").filter((w) => /[\p{L}\p{N}]/u.test(w)).length;

test("respuesta directa de 40 a 70 palabras justo debajo del h1", () => {
  for (const p of [...GUIDES.map(([p]) => p), "/protocolos", "/en/protocols", "/para-it", "/en/for-it"]) {
    const n = wordCount(firstAnswer(page(p)));
    assert.ok(n >= 40 && n <= 70, `${p}: ${n} palabras`);
  }
});

test("guía de NAS: el HowTo de JSON-LD coincide con los pasos visibles y solo está ahí", () => {
  const howto = (src) => JSON.parse(src.match(/<script type="application\/ld\+json">([\s\S]*?)<\/script>/)[1])["@graph"].find((n) => n["@type"] === "HowTo");
  for (const [p, other] of GUIDES) {
    const src = page(p);
    const visible = [...src.matchAll(/<li id="([^"]+)"><h3>(.*?)<\/h3><p>(.*?)<\/p><\/li>/g)].map(([, id, name, text]) => ({ id, name: plain(name), text: plain(text) }));
    const h = howto(src);
    assert.equal(visible.length, 7, p);
    assert.equal(h.name, plain(src.match(/<h1>(.*?)<\/h1>/)[1]));
    assert.deepEqual(h.step.map((s) => ({ id: s.url.split("#")[1], name: s.name, text: s.text })), visible);
    assert.ok(src.includes(`hreflang="${other.startsWith("/en/") ? "en" : "es"}" href="${ORIGIN}${other}"`), p);
  }
  for (const { path, src } of pages) if (!GUIDES.some(([p]) => p === path)) assert.equal(howto(src), undefined, path);
});

test("guía de NAS: enlazada desde portada, protocolos, ayuda y llms.txt", () => {
  const llms = readFileSync(join(pub, "llms.txt"), "utf8");
  for (const [p, froms] of [[GUIDES[0][0], ["/", "/protocolos", "/ayuda"]], [GUIDES[1][0], ["/en/", "/en/protocols", "/en/help"]]]) {
    for (const from of froms) {
      const main = page(from).match(/<main[\s\S]*<\/main>/)[0];
      assert.match(main, new RegExp(`href="${p}[#"]`), from);
    }
    assert.ok(llms.includes(`(${ORIGIN}${p})`), p);
  }
});
