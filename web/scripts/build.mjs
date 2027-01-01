// Genera web/public/ a partir de content/*.mjs, src/site.css y media/.
// Sin dependencias: solo Node 20+. Uso: npm run build
//
// - Páginas ES (principal) y EN (/en/) con la misma cabecera SEO, hreflang y JSON-LD.
// - CSS en línea (un <style> por página) con su hash en la CSP: no hay scripts en línea.
// - Solo con ANALYTICS_ENABLED (site.config.mjs; apagado por defecto): cargador propio
//   /assets/analytics-consent.js (nombre fijo, copiado desde src/): DataBuddy queda desactivado por defecto y solo se inyecta tras aceptación expresa (SC-7 / B4 opción 1).
//   Nunca se incluye en /ayuda, /ayuda/enviada, /en/help ni /en/help/sent.
// - Imágenes en /assets/ con hash de contenido en el nombre (caché immutable).
// - sitemap.xml, robots.txt, llms.txt, /.well-known/security.txt, 404.html.
// - Formulario de ayuda (/ayuda, /en/help) sin el widget de Turnstile: lo inserta el worker con
//   el site key del entorno (src/help-form.js). Confirmación noindex en SENT_PATHS.
// - src/csp-hashes.js con los hashes de los <style> en línea.
// - Modo publicación por defecto; WEB_BUILD_MODE=draft admite el marcador del responsable
//   (content/controller.mjs, scripts/publish-guard.mjs).
import { createHash } from "node:crypto";
import { readFileSync, writeFileSync, mkdirSync, rmSync, readdirSync, copyFileSync } from "node:fs";
import { join, dirname, extname, basename } from "node:path";
import { fileURLToPath } from "node:url";
import { ORIGIN, CONTACT_URL, APP_NAME, VERSION, MIN_ANDROID, PACKAGE, PLAY_URL, PLAY_PRICE, LAST_REVIEWED, ANALYTICS_ENABLED } from "../site.config.mjs";
import * as es from "../content/es.mjs";
import * as en from "../content/en.mjs";
import { esc } from "../content/helpers.mjs";
import { renderHelpForm, SENT_PATHS } from "../src/help-form.js";
import { buildMode, controllerProblems } from "./publish-guard.mjs";

// Antes de tocar public/: en modo publicación el responsable tiene que estar rellenado (ADR-87).
const mode = buildMode();
const problems = controllerProblems({ mode });
if (problems.length) {
  console.error(`Build (modo ${mode}) cancelado:\n- ${problems.join("\n- ")}`);
  process.exit(1);
}

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const pub = join(root, "public");
const media = join(root, "media");
// Páginas del formulario de ayuda y sus confirmaciones: ni aviso ni cargador ni analítica (B3).
const NO_ANALYTICS_PATHS = new Set(["/ayuda", "/ayuda/enviada", "/en/help", "/en/help/sent"]);

rmSync(pub, { recursive: true, force: true });
mkdirSync(join(pub, "assets"), { recursive: true });
mkdirSync(join(pub, "en"), { recursive: true });
mkdirSync(join(pub, ".well-known"), { recursive: true });

const sha256 = (buf) => createHash("sha256").update(buf).digest();
const write = (rel, content) => {
  const p = join(pub, rel);
  mkdirSync(dirname(p), { recursive: true });
  writeFileSync(p, content);
};

// ---------- Imágenes con hash ----------
const asset = {};
for (const name of readdirSync(media).sort()) {
  if (name.startsWith("icon-")) continue; // van a la raíz con nombre fijo (abajo)
  const buf = readFileSync(join(media, name));
  const ext = extname(name);
  const hashed = `${basename(name, ext)}-${sha256(buf).toString("hex").slice(0, 8)}${ext}`;
  writeFileSync(join(pub, "assets", hashed), buf);
  asset[name] = `/assets/${hashed}`;
}
// Cargador de consentimiento: nombre fijo para que la CSP pueda autorizar solo ese fichero.
if (ANALYTICS_ENABLED) copyFileSync(join(root, "src", "analytics-consent.js"), join(pub, "assets", "analytics-consent.js"));

// Iconos en la raíz con nombre fijo (los piden navegadores y herramientas sin leer el HTML).
copyFileSync(join(media, "icon-180.png"), join(pub, "apple-touch-icon.png"));
copyFileSync(join(media, "icon-192.png"), join(pub, "icon-192.png"));
writeFileSync(join(pub, "favicon.ico"), ico([join(media, "icon-16.png"), join(media, "icon-32.png")]));

// favicon.ico con PNG embebidos (formato ICO admitido desde Windows Vista y en todos los navegadores).
function ico(files) {
  const pngs = files.map((f) => readFileSync(f));
  const header = Buffer.alloc(6);
  header.writeUInt16LE(0, 0);
  header.writeUInt16LE(1, 2);
  header.writeUInt16LE(pngs.length, 4);
  let offset = 6 + 16 * pngs.length;
  const dir = pngs.map((png) => {
    const e = Buffer.alloc(16);
    const w = png.readUInt32BE(16);
    const h = png.readUInt32BE(20);
    e.writeUInt8(w >= 256 ? 0 : w, 0);
    e.writeUInt8(h >= 256 ? 0 : h, 1);
    e.writeUInt16LE(1, 4);
    e.writeUInt16LE(32, 6);
    e.writeUInt32LE(png.length, 8);
    e.writeUInt32LE(offset, 12);
    offset += png.length;
    return e;
  });
  return Buffer.concat([header, ...dir, ...pngs]);
}

// ---------- CSS en línea ----------
const css = readFileSync(join(root, "src", "site.css"), "utf8").trim();

// ---------- Páginas ----------
const locales = { es, en };
const byId = (loc, id) => locales[loc].pages.find((p) => p.id === id);
// Fecha de modificación de una página (JSON-LD dateModified y lastmod del sitemap): la de su campo
// `updated` si se cambió después de la última revisión general, o LAST_REVIEWED.
const lastModified = (page) => (page.updated && page.updated > LAST_REVIEWED ? page.updated : LAST_REVIEWED);
const fileFor = (path) => (path.endsWith("/") ? `${path}index.html` : `${path}.html`).slice(1);
const abs = (path) => ORIGIN + path;
const OG_IMAGE = abs(asset["og.jpg"]);
const LOGO = abs("/icon-192.png");

for (const loc of ["es", "en"]) {
  const other = loc === "es" ? "en" : "es";
  for (const p of locales[loc].pages) {
    const alt = byId(other, p.id);
    if (!alt) throw new Error(`Falta la página ${p.id} en ${other}`);
  }
}

function jsonLd(loc, page) {
  const { ui, pages } = locales[loc];
  const home = pages.find((p) => p.id === "home");
  const url = abs(page.path);
  const graph = [
    {
      "@type": "Organization",
      "@id": `${ORIGIN}/#organization`,
      name: APP_NAME,
      url: `${ORIGIN}/`,
      logo: LOGO,
    },
    {
      "@type": "WebSite",
      "@id": `${ORIGIN}/#website`,
      url: `${ORIGIN}/`,
      name: APP_NAME,
      inLanguage: ["es", "en"],
      publisher: { "@id": `${ORIGIN}/#organization` },
    },
    {
      "@type": "SoftwareApplication",
      "@id": `${ORIGIN}/#app`,
      name: APP_NAME,
      operatingSystem: "Android",
      applicationCategory: "BusinessApplication",
      softwareVersion: VERSION,
      softwareRequirements: `Android ${MIN_ANDROID}+`,
      inLanguage: ["es", "en"],
      image: OG_IMAGE,
      url: `${ORIGIN}/`,
      description: home.description,
      installUrl: PLAY_URL,
      sameAs: PLAY_URL,
      // La ficha de Google Play publica la app con precio 0 (site.config.mjs).
      offers: { "@type": "Offer", price: PLAY_PRICE.amount, priceCurrency: PLAY_PRICE.currency, url: PLAY_URL },
      publisher: { "@id": `${ORIGIN}/#organization` },
    },
    {
      "@type": "WebPage",
      "@id": `${url}#page`,
      url,
      name: page.title,
      description: page.description,
      inLanguage: ui.lang,
      isPartOf: { "@id": `${ORIGIN}/#website` },
      about: { "@id": `${ORIGIN}/#app` },
      primaryImageOfPage: OG_IMAGE,
      dateModified: lastModified(page),
    },
  ];
  if (page.id !== "home") {
    graph.push({
      "@type": "BreadcrumbList",
      "@id": `${url}#breadcrumb`,
      itemListElement: [
        { "@type": "ListItem", position: 1, name: ui.home, item: abs(home.path) },
        { "@type": "ListItem", position: 2, name: page.nav, item: url },
      ],
    });
  }
  if (page.faq) {
    graph.push({
      "@type": "FAQPage",
      "@id": `${url}#faq`,
      inLanguage: ui.lang,
      mainEntity: page.faq.map((f) => ({
        "@type": "Question",
        name: f.q,
        acceptedAnswer: { "@type": "Answer", text: f.a },
      })),
    });
  }
  if (page.howto) {
    // Mismos pasos que la lista visible (howtoHtml).
    graph.push({
      "@type": "HowTo",
      "@id": `${url}#howto`,
      name: page.h1,
      description: page.description,
      inLanguage: ui.lang,
      mainEntityOfPage: { "@id": `${url}#page` },
      step: page.howto.map((s, i) => ({
        "@type": "HowToStep",
        position: i + 1,
        name: s.name,
        text: s.text,
        url: `${url}#${ui.stepId}-${i + 1}`,
      })),
    });
  }
  // `<` escapado: el JSON no puede cerrar la etiqueta <script>.
  return JSON.stringify({ "@context": "https://schema.org", "@graph": graph }).replace(/</g, "\\u003c");
}

function head({ lang, title, description, canonical, alternates, locale, localeAlt, ld, robots, analytics = true }) {
  return `<!DOCTYPE html>
<html lang="${lang}">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${esc(title)}</title>
<meta name="description" content="${esc(description)}">
${robots ? `<meta name="robots" content="${robots}">\n` : ""}${canonical ? `<link rel="canonical" href="${canonical}">\n` : ""}${(alternates ?? []).map((a) => `<link rel="alternate" hreflang="${a.hreflang}" href="${a.href}">`).join("\n")}
<meta name="theme-color" content="#09273a">
<meta name="color-scheme" content="light">
<link rel="icon" href="/favicon.ico" sizes="32x32">
<link rel="icon" type="image/png" sizes="192x192" href="/icon-192.png">
<link rel="apple-touch-icon" href="/apple-touch-icon.png">
<meta property="og:site_name" content="${APP_NAME}">
<meta property="og:type" content="website">
<meta property="og:locale" content="${locale}">
${localeAlt ? `<meta property="og:locale:alternate" content="${localeAlt}">\n` : ""}${canonical ? `<meta property="og:url" content="${canonical}">\n` : ""}<meta property="og:title" content="${esc(title)}">
<meta property="og:description" content="${esc(description)}">
<meta property="og:image" content="${OG_IMAGE}">
<meta property="og:image:type" content="image/jpeg">
<meta property="og:image:width" content="1200">
<meta property="og:image:height" content="630">
<meta property="og:image:alt" content="${esc(lang === "es" ? "ShareOn: cliente de archivos para Android con SMB 3, SFTP, FTPS, WebDAV y S3, gestionable desde tu MDM" : "ShareOn: one Android file client for SMB 3, SFTP, FTPS, WebDAV and S3, manageable from your MDM")}">
<meta name="twitter:card" content="summary_large_image">
<meta name="twitter:title" content="${esc(title)}">
<meta name="twitter:description" content="${esc(description)}">
<meta name="twitter:image" content="${OG_IMAGE}">
${ld ? `<script type="application/ld+json">${ld}</script>\n` : ""}<style>${css}</style>
${ANALYTICS_ENABLED && analytics ? '<script src="/assets/analytics-consent.js" defer></script>\n' : ""}</head>`;
}

function header(loc, current) {
  const { ui, pages } = locales[loc];
  const other = loc === "es" ? "en" : "es";
  const target = current ? byId(other, current.id).path : locales[other].pages[0].path;
  const home = pages[0].path;
  const items = pages
    .map((p) => `<li><a href="${p.path}"${current && p.id === current.id ? ' aria-current="page"' : ""}>${p.nav}</a></li>`)
    .join("");
  return `<a class="skip" href="#contenido">${ui.skip}</a>
<header class="site-head"><div class="wrap">
<a class="brand" href="${home}"><img src="${asset["logo-64.webp"]}" width="32" height="32" alt="">${APP_NAME}</a>
<nav class="nav" aria-label="${ui.navLabel}"><ul>${items}</ul></nav>
<div class="lang"><a href="${target}" hreflang="${other}" lang="${other}">${ui.langSwitch}</a></div>
</div></header>`;
}

function footer(loc) {
  const { ui, pages } = locales[loc];
  return `<footer class="site-foot"><div class="wrap">
<nav aria-label="${ui.footerNav}"><ul>${pages.map((p) => `<li><a href="${p.path}">${p.nav}</a></li>`).join("")}<li><a href="/llms.txt">llms.txt</a></li></ul></nav>
<p>${ui.footerStatus}</p>
<p>${ui.footerContact}</p>
<p>${ui.footerReviewed}</p>
</div></footer>`;
}

function faqHtml(faq) {
  return `<dl class="faq">${faq.map((f) => `<dt>${esc(f.q)}</dt><dd>${esc(f.a)}</dd>`).join("")}</dl>`;
}

// Los pasos son texto sin etiquetas: el JSON-LD los reutiliza tal cual.
function howtoHtml(steps, stepId) {
  return `<ol class="steps">${steps.map((s, i) => `<li id="${stepId}-${i + 1}"><h3>${esc(s.name)}</h3><p>${esc(s.text)}</p></li>`).join("")}</ol>`;
}

const fill = (html, page, loc) =>
  html
    .replace("{{helpform}}", () => renderHelpForm(loc))
    .replace(/\{\{img:([^}]+)\}\}/g, (_, n) => {
      if (!asset[n]) throw new Error(`Imagen desconocida: ${n}`);
      return asset[n];
    })
    .replace("{{howto}}", () => (page.howto ? howtoHtml(page.howto, locales[loc].ui.stepId) : ""))
    .replace("{{faq}}", page.faq ? faqHtml(page.faq) : "");

function render(loc, page) {
  const { ui, pages } = locales[loc];
  const other = loc === "es" ? "en" : "es";
  const alt = byId(other, page.id);
  const esPath = loc === "es" ? page.path : alt.path;
  const enPath = loc === "en" ? page.path : alt.path;
  const top = page.hero
    ? `<section class="hero"><div class="wrap">
<h1>${page.h1}</h1>
${fill(page.intro, page, loc)}
</div></section>`
    : `<div class="page-head"><div class="wrap">
<nav class="crumbs" aria-label="${ui.crumbsLabel}"><ol><li><a href="${pages[0].path}">${ui.home}</a></li><li aria-current="page">${page.nav}</li></ol></nav>
<h1>${page.h1}</h1>
${fill(page.intro, page, loc)}
</div></div>`;
  return `${head({
    lang: ui.lang,
    title: page.title,
    description: page.description,
    canonical: abs(page.path),
    alternates: [
      { hreflang: "es", href: abs(esPath) },
      { hreflang: "en", href: abs(enPath) },
      { hreflang: "x-default", href: abs(esPath) },
    ],
    locale: ui.locale,
    localeAlt: locales[other].ui.locale,
    ld: jsonLd(loc, page),
    analytics: !NO_ANALYTICS_PATHS.has(page.path),
  })}
<body>
${header(loc, page)}
<main id="contenido" tabindex="-1">
${top}
<div class="wrap">
${fill(page.body, page, loc)}
</div>
</main>
${footer(loc)}
</body>
</html>
`;
}

for (const loc of ["es", "en"]) {
  for (const page of locales[loc].pages) write(fileFor(page.path), render(loc, page));
}

// 404 bilingüe: Workers Static Assets la sirve con estado 404 (not_found_handling).
write(
  "404.html",
  `${head({
    lang: "es",
    title: `${es.notFound.title} · ${en.notFound.title} | ${APP_NAME}`,
    description: "La página no existe. This page does not exist.",
    locale: es.ui.locale,
    robots: "noindex",
  })}
<body>
${header("es", null)}
<main id="contenido" tabindex="-1">
<div class="page-head"><div class="wrap"><h1>${es.notFound.h1}</h1></div></div>
<div class="wrap">
${es.notFound.body}
<section lang="en"><h2>${en.notFound.h1}</h2>
${en.notFound.body}
</section>
</div>
</main>
${footer("es")}
</body>
</html>
`,
);

// Confirmación del formulario de ayuda: noindex, fuera del sitemap y del menú.
for (const loc of ["es", "en"]) {
  const other = loc === "es" ? "en" : "es";
  const { ui } = locales[loc];
  const s = locales[loc].helpSent;
  const help = byId(loc, "help");
  write(
    fileFor(SENT_PATHS[loc]),
    `${head({
      lang: ui.lang,
      title: `${s.title} | ${APP_NAME}`,
      description: s.description,
      locale: ui.locale,
      robots: "noindex",
      analytics: false,
    })}
<body>
${header(loc, null).replace(/(<div class="lang"><a href=")[^"]+/, `$1${SENT_PATHS[other]}`)}
<main id="contenido" tabindex="-1">
<div class="page-head"><div class="wrap">
<nav class="crumbs" aria-label="${ui.crumbsLabel}"><ol><li><a href="${locales[loc].pages[0].path}">${ui.home}</a></li><li><a href="${help.path}">${help.nav}</a></li><li aria-current="page">${s.h1}</li></ol></nav>
<h1>${s.h1}</h1>
</div></div>
<div class="wrap">
${s.body}
</div>
</main>
${footer(loc)}
</body>
</html>
`,
  );
}

// ---------- sitemap.xml ----------
const urls = es.pages
  .map((p) => {
    const e = byId("en", p.id);
    const links = [
      ["es", p.path],
      ["en", e.path],
      ["x-default", p.path],
    ]
      .map(([h, path]) => `    <xhtml:link rel="alternate" hreflang="${h}" href="${abs(path)}"/>`)
      .join("\n");
    return [
      [p.path, p],
      [e.path, e],
    ]
      .map(([path, page]) => `  <url>\n    <loc>${abs(path)}</loc>\n    <lastmod>${lastModified(page)}</lastmod>\n${links}\n  </url>`)
      .join("\n");
  })
  .join("\n");
write(
  "sitemap.xml",
  `<?xml version="1.0" encoding="UTF-8"?>
<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9" xmlns:xhtml="http://www.w3.org/1999/xhtml">
${urls}
</urlset>
`,
);

write("robots.txt", `User-agent: *\nAllow: /\n\nSitemap: ${ORIGIN}/sitemap.xml\n`);

// ---------- security.txt (RFC 9116) ----------
const expires = new Date(`${LAST_REVIEWED}T00:00:00Z`);
expires.setUTCFullYear(expires.getUTCFullYear() + 1);
write(
  ".well-known/security.txt",
  `Contact: ${CONTACT_URL}
Expires: ${expires.toISOString().replace(".000", "")}
Preferred-Languages: es, en
Canonical: ${ORIGIN}/.well-known/security.txt
Policy: ${ORIGIN}/seguridad#informar
`,
);

// ---------- llms.txt ----------
const line = (loc, id) => {
  const p = byId(loc, id);
  return `[${p.nav}](${abs(p.path)})`;
};
write(
  "llms.txt",
  `# ${APP_NAME}

> ${es.pages[0].description}
> ${en.pages[0].description}

## Resumen / Summary

ShareOn (${VERSION}, paquete \`${PACKAGE}\`) es un cliente de archivos remotos para Android ${MIN_ANDROID} (API 26) o posterior, publicado en Producción de Google Play. Permite explorar, previsualizar (imágenes, texto y PDF), descargar, subir, organizar y sincronizar carpetas por SMB 3, SFTP, FTPS, FTP, WebDAV y S3, con conexión directa entre el dispositivo y el servidor configurado (o un proveedor externo, si la organización lo configura por MDM).

ShareOn (${VERSION}, package \`${PACKAGE}\`) is a remote file client for Android ${MIN_ANDROID} (API 26) or later, released to Production on Google Play. It lets users browse, preview (images, text and PDF), download, upload, organise and sync folders over SMB 3, SFTP, FTPS, FTP, WebDAV and S3, connecting directly from the device to the configured server (or to an external provider, if the organisation sets one up through its MDM).

## Datos clave / Key facts

- Versión / Version: ${VERSION} en Producción de Google Play / in Production on Google Play (${PLAY_URL}). Descarga gratuita / Free to download.
- Plataforma / Platform: Android ${MIN_ANDROID}+ (API 26+), interfaz en español e inglés / Spanish and English interface.
- Protocolos / Protocols: SMB 3 (smbj 0.15, NTLMv2, cifrado por defecto / encrypted by default), SFTP (sshj 0.40, contraseña o clave OpenSSH/PEM, huella \`SHA256:…\` / password or OpenSSH/PEM key, \`SHA256:…\` pinning), FTPS explícito (AUTH TLS / explicit AUTH TLS), FTP (sin cifrar, desactivable por IT / unencrypted, disableable by IT), WebDAV (HTTPS o HTTP, Basic y Digest con preferencia SHA-256 / Basic and Digest preferring SHA-256) y S3 compatible (Firma V4, path-style / Signature V4, path-style).
- Sincronización / Sync: periódica opcional, programada cada 6 horas con WorkManager en redes sin límite de datos (normalmente Wi-Fi) y con la batería no baja; Android puede retrasarla. No propaga borrados y marca como conflicto cualquier archivo modificado en ambos lados / Optional periodic sync, scheduled every 6 hours with WorkManager on unmetered networks (normally Wi-Fi) while the battery is not low; Android may delay it. Does not propagate deletions and flags files modified on both sides as conflicts.
- Selección múltiple (1.4.0) / Multi-select (1.4.0): pulsación larga para seleccionar varios archivos y descargarlos o eliminarlos en lote, con políticas DLP y eventos de auditoría por archivo / long press to select several files and download or delete them at once, with DLP policies and audit events per file.
- Administración IT / IT management: configuración gestionada de Android Enterprise (39 claves opcionales en \`app_restrictions.xml\`: 35 para protocolos y políticas MDM y 4 para proveedores externos), bloqueo de conexiones, controles DLP, huellas SFTP obligatorias y auditoría opcional hacia SIEM (JSON, CEF o Splunk HEC sobre HTTPS o syslog TLS) / Android Enterprise managed configuration (39 optional keys in \`app_restrictions.xml\`: 35 for protocols and MDM policies and 4 for external providers), connection locking, DLP controls, mandatory SFTP host keys and optional SIEM audit (JSON, CEF or Splunk HEC over HTTPS or syslog TLS).
- Seguridad y privacidad / Security and privacy: secretos cifrados con AES-256-GCM y Android Keystore, \`allowBackup=false\`, sin servidores intermedios propios, sin SDK de analítica, publicidad ni informes de fallos en la app Android; si la organización configura por MDM un proveedor externo y el usuario inicia sesión, los tokens se guardan cifrados en el dispositivo y los archivos de esa conexión van a ese proveedor / secrets encrypted with AES-256-GCM and Android Keystore, \`allowBackup=false\`, no own intermediary servers, no analytics, advertising or crash-reporting SDK in the Android app; if the organisation sets up an external provider through its MDM and the user signs in, the tokens are stored encrypted on the device and the files of that connection go to that provider.
${ANALYTICS_ENABLED ? "" : "- Esta web / This website: no usa analítica ni cookies propias; el único script de terceros es Cloudflare Turnstile, solo en el formulario de ayuda / uses no analytics or cookies of its own; the only third-party script is Cloudflare Turnstile, only on the help form.\n"}- Limitaciones conocidas / Known limitations: SMB solo NTLMv2 (sin Kerberos ni AD DS); FTPS solo en modo explícito; S3 sin credenciales temporales STS; sin bóvedas Cryptomator ni URL de configuración remota; la entrega de configuración desde una consola EMM real no se ha probado todavía / SMB NTLMv2 only (no Kerberos or AD DS); FTPS explicit mode only; S3 without temporary STS credentials; no Cryptomator vaults or remote configuration URL; delivery from a real EMM console has not been tested yet.
- Contacto y ayuda / Contact and help: ${abs(byId("es", "help").path)} · ${abs(byId("en", "help").path)} (formulario, sin correo público / form, no public email).
- Revisión / Last reviewed: ${LAST_REVIEWED}.

## Páginas / Pages

- ${line("es", "home")} · ${line("en", "home")}
- ${line("es", "nas")} · ${line("en", "nas")}: cómo sincronizar una carpeta de Android con un NAS por SMB y Wi-Fi, límites y errores de conexión / how to sync an Android folder with a NAS over SMB and Wi-Fi, limits and connection errors.
- ${line("es", "it")} · ${line("en", "it")}: claves de configuración gestionada, políticas DLP, auditoría SIEM / managed configuration keys, DLP policies, SIEM audit.
- ${line("es", "security")} · ${line("en", "security")}
- ${line("es", "protocols")} · ${line("en", "protocols")}
- ${line("es", "changelog")} · ${line("en", "changelog")}
- ${line("es", "privacy")} · ${line("en", "privacy")}
- ${line("es", "help")} · ${line("en", "help")}: formulario de ayuda (problemas con la app, otras consultas) / help form (app problems, other questions).
`,
);

// ---------- Hashes de la CSP ----------
const styleHashes = new Set();
const scriptHashes = new Set();
function* htmlFiles(dir) {
  for (const e of readdirSync(dir, { withFileTypes: true })) {
    const p = join(dir, e.name);
    if (e.isDirectory()) yield* htmlFiles(p);
    else if (e.name.endsWith(".html")) yield p;
  }
}
for (const f of htmlFiles(pub)) {
  const html = readFileSync(f, "utf8");
  for (const m of html.matchAll(/<style>([\s\S]*?)<\/style>/g)) styleHashes.add(`'sha256-${sha256(m[1]).toString("base64")}'`);
  for (const m of html.matchAll(/<script\b([^>]*)>([\s\S]*?)<\/script>/g)) {
    // Los <script src externos> y los datos JSON-LD no son código en línea: no necesitan hash.
    if (!/application\/ld\+json/.test(m[1]) && !/\ssrc=/.test(m[1])) {
      scriptHashes.add(`'sha256-${sha256(m[2]).toString("base64")}'`);
    }
  }
  if (/\sstyle\s*=|\son[a-z]+\s*=/i.test(html.replace(/<script[\s\S]*?<\/script>/g, ""))) {
    throw new Error(`${f}: atributo style= u on*= en línea; la CSP no lo permite.`);
  }
}
if (scriptHashes.size) throw new Error("Hay <script> ejecutables en línea; la CSP solo permite los ficheros externos fijados.");
writeFileSync(
  join(root, "src", "csp-hashes.js"),
  `// GENERADO por scripts/build.mjs. No editar a mano.
// Hashes de los <style> en línea de public/. Cambiar src/site.css exige \`npm run build\`.
export const STYLE_HASHES = ${JSON.stringify([...styleHashes].sort(), null, 2)};
`,
);

console.log(`[${mode}] public/: ${es.pages.length + en.pages.length} páginas + 404 + 2 confirmaciones, ${Object.keys(asset).length} imágenes, ${styleHashes.size} hash(es) de estilo.`);
