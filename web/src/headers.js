// Cabeceras de seguridad y de caché que el worker pone en cada respuesta.
// Módulo aparte porque un Worker trata cada export con nombre de src/worker.js
// como un entrypoint.

import { STYLE_HASHES } from "./csp-hashes.js";
import { ANALYTICS_ENABLED } from "../site.config.mjs";

// Host canónico (dominio propio). Debe coincidir con ORIGIN de site.config.mjs (lo comprueba
// tests/unit/worker.test.mjs).
export const CANONICAL_HOST = "shareon.securecontacts.app";
// `wrangler dev`: sin redirección a https ni noindex (para medir con Lighthouse en local).
export const LOCAL_HOSTS = new Set(["localhost", "127.0.0.1", "[::1]"]);

// Solo con ANALYTICS_ENABLED (site.config.mjs); apagada, todas las páginas usan CSP_BASE.
// SC-7 / B4 opción 1: DataBuddy solo se carga tras consentimiento expreso, desde el cargador
// propio del mismo origen. CSP3 exige host en script-src: la entrada del cargador se forma con
// url.origin + "/assets/analytics-consent.js" en cada respuesta, sin URL fijas de entorno, sin
// 'self' ni comodines. connect-src añade el colector, pero img-src no incluye /px.jpg (sin usePixel).
export const DATABUDDY_SCRIPT_URL = "https://cdn.databuddy.cc/databuddy.2026-12-21.1.js";
export const ANALYTICS_LOADER_PATH = "/assets/analytics-consent.js";
export const DATABUDDY_BASKET = "https://basket.databuddy.cc";

// Base idéntica a master: CSP_HELP y las confirmaciones no llevan ningún origen de DataBuddy.
// Los <script type="application/ld+json"> son datos y el navegador no los ejecuta, así que la CSP
// no les afecta.
export const CSP_BASE = [
  "default-src 'none'",
  "script-src 'none'",
  `style-src ${STYLE_HASHES.join(" ")}`,
  "img-src 'self'",
  "font-src 'none'",
  // 'self' y no 'none': herramientas como Lighthouse leen /robots.txt desde la página.
  "connect-src 'self'",
  "manifest-src 'self'",
  "base-uri 'none'",
  "form-action 'none'",
  "frame-ancestors 'none'",
  "object-src 'none'",
].join("; ");

// CSP general para un origen dado (siempre url.origin en withHeaders; aquí se exporta para el
// origen canónico y las pruebas).
export const cspFor = (origin) =>
  ANALYTICS_ENABLED
    ? CSP_BASE.replace("script-src 'none'", `script-src ${DATABUDDY_SCRIPT_URL} ${origin}${ANALYTICS_LOADER_PATH}`).replace(
        "connect-src 'self'",
        `connect-src 'self' ${DATABUDDY_BASKET}`,
      )
    : CSP_BASE;
export const CSP = cspFor(`https://${CANONICAL_HOST}`);

// Páginas del formulario de ayuda (/ayuda, /en/help): CSP exactamente como en master, con
// Cloudflare Turnstile (https://developers.cloudflare.com/turnstile/reference/content-security-policy/)
// y el envío del formulario al propio origen. Sin ningún origen de DataBuddy ni 'unsafe-*'.
export const TURNSTILE_ORIGIN = "https://challenges.cloudflare.com";
export const CSP_HELP = CSP_BASE.replace("script-src 'none'", `script-src ${TURNSTILE_ORIGIN}`)
  .replace("form-action 'none'", "form-action 'self'")
  .replace("object-src 'none'", `object-src 'none'; frame-src ${TURNSTILE_ORIGIN}`);
export const HELP_CSP_PATHS = new Set(["/ayuda", "/en/help"]);
// Confirmaciones noindex: CSP base de master (sin Turnstile ni DataBuddy).
export const SENT_CSP_PATHS = new Set(["/ayuda/enviada", "/en/help/sent"]);

export const SECURITY_HEADERS = {
  "Strict-Transport-Security": "max-age=31536000; includeSubDomains",
  "Content-Security-Policy": CSP,
  "X-Content-Type-Options": "nosniff",
  "Referrer-Policy": "strict-origin-when-cross-origin",
  "Permissions-Policy":
    "accelerometer=(), camera=(), geolocation=(), gyroscope=(), magnetometer=(), microphone=(), payment=(), usb=()",
  "X-Frame-Options": "DENY",
  "Cross-Origin-Opener-Policy": "same-origin",
  "Cross-Origin-Resource-Policy": "same-origin",
};

// Ficheros con hash de contenido en el nombre (los genera scripts/build.mjs).
const HASHED_ASSET = /^\/assets\/[a-z0-9-]+-[0-9a-f]{8}\.(?:webp|avif|png|jpg|svg|css|js|woff2)$/;

export function cacheControlFor(pathname, contentType) {
  if (HASHED_ASSET.test(pathname)) return "public, max-age=31536000, immutable";
  if ((contentType ?? "").startsWith("text/html")) return "public, max-age=0, must-revalidate";
  // favicon.ico, iconos, robots.txt, sitemap.xml, llms.txt, security.txt.
  return "public, max-age=3600, must-revalidate";
}

// Añade charset=utf-8 a HTML, texto plano y XML cuando Workers Static Assets no lo incluye.
export function withUtf8Charset(contentType) {
  if (!contentType || /;\s*charset=/i.test(contentType)) return contentType;
  const mime = contentType.split(";", 1)[0].trim().toLowerCase();
  if (mime === "text/html" || mime === "text/plain" || mime === "application/xml" || mime === "text/xml") {
    return `${contentType.trim()}; charset=utf-8`;
  }
  return contentType;
}

export function withHeaders(response, url) {
  const res = new Response(response.body, response);
  const contentType = res.headers.get("Content-Type");
  const normalizedType = withUtf8Charset(contentType);
  if (normalizedType && normalizedType !== contentType) res.headers.set("Content-Type", normalizedType);
  for (const [k, v] of Object.entries(SECURITY_HEADERS)) res.headers.set(k, v);
  res.headers.set("Content-Security-Policy", cspFor(url.origin));
  if (HELP_CSP_PATHS.has(url.pathname)) res.headers.set("Content-Security-Policy", CSP_HELP);
  else if (SENT_CSP_PATHS.has(url.pathname)) res.headers.set("Content-Security-Policy", CSP_BASE);
  if (res.status === 200 || res.status === 304) {
    res.headers.set("Cache-Control", cacheControlFor(url.pathname, res.headers.get("Content-Type")));
  } else {
    res.headers.set("Cache-Control", "no-store");
  }
  // Todo lo que no es el host canónico: que no se indexe.
  if (url.hostname !== CANONICAL_HOST && !LOCAL_HOSTS.has(url.hostname)) res.headers.set("X-Robots-Tag", "noindex");
  return res;
}
