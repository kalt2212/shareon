// Configuración única del sitio. Lo que cambie aquí se aplica a todas las páginas
// al ejecutar `npm run build`.

// Dirección pública: dominio propio del Worker (route custom_domain en wrangler.jsonc). El worker
// no tiene URL de workers.dev (workers_dev: false).
export const ORIGIN = "https://shareon.securecontacts.app";
export const CANONICAL_HOST = new URL(ORIGIN).hostname;

// Contacto: la web no muestra ninguna dirección de
// correo. Todo contacto (dudas, privacidad, seguridad y security.txt) va al
// formulario de ayuda, que envía por correo al destino configurado como secreto.
export const CONTACT_URL = `${ORIGIN}/ayuda`;

export const APP_NAME = "Shareon"; // app_name en app/src/main/res/values/strings.xml
export const PACKAGE = "app.shareon";
// Versión publicada en Producción de Google Play (CHANGELOG.md, versionName en
// app/build.gradle.kts).
export const VERSION = "1.4.0";
// Ficha pública de la app.
export const PLAY_URL = `https://play.google.com/store/apps/details?id=${PACKAGE}`;
// Precio que publica esa ficha (0: gratis), comprobado el 2026-12-29. Si cambia, cambia también los
// textos «gratis» / «free» de content/ y scripts/build.mjs.
export const PLAY_PRICE = { amount: "0", currency: "EUR" };
export const MIN_ANDROID = "8.0";

// Único interruptor de la analítica de la web (DataBuddy). Apagada hasta que seguridad la apruebe
// (ADR-146). En false no se publica el cargador ni el aviso, la CSP no admite databuddy.cc y
// Privacidad y llms.txt dicen que la web no usa analítica. Para activarla: true, `npm run build` y PR.
export const ANALYTICS_ENABLED = false;

// Fecha de la última revisión del contenido frente al repositorio.
export const LAST_REVIEWED = "2026-12-29";
