// Formulario de ayuda (/ayuda y /en/help): textos, HTML y validación compartidos.
// Lo usan scripts/build.mjs (página estática, sin errores ni widget) y src/worker.js (inserta
// el widget de Turnstile con el site key del entorno y, tras un envío con errores, vuelve a
// pintar el formulario con los valores y los mensajes). Módulo aparte porque un Worker trata
// cada export con nombre de src/worker.js como un entrypoint.

export const HELP_PATHS = { es: "/ayuda", en: "/en/help" };
export const SENT_PATHS = { es: "/ayuda/enviada", en: "/en/help/sent" };
export const PRIVACY_ANCHOR = { es: "/privacidad#formulario-ayuda", en: "/en/privacy#help-form" };

// Remitente del correo: una dirección de la zona securecontacts.app (no es un buzón: no se
// responde a ella, el Reply-To es el correo de quien escribe). La dirección de destino NO
// está en el repositorio: es el secreto SUPPORT_DESTINATION (web/RUNBOOK.md).
export const HELP_SENDER = "ayuda-web@securecontacts.app";
export const SUBJECT_PREFIX = "[ShareOn ayuda]";

export const LIMITS = { name: 100, email: 254, message: 4000, messageMin: 10, body: 16384 };
export const TOPICS = ["app", "other"];
// Parámetro de la URL que elige el tema al abrir el formulario (p. ej., /ayuda?tema=app).
export const TOPIC_PARAM = { es: "tema", en: "topic" };

// Marcadores en el HTML estático. El worker sustituye el formulario entero (entre FORM_START
// y FORM_END) en cada respuesta de /ayuda y /en/help.
export const FORM_START = "<!-- help-form -->";
export const FORM_END = "<!-- /help-form -->";

export const TEXT = {
  es: {
    topicLabels: { app: "Problema con la app", other: "Otra consulta" },
    name: "Nombre",
    optional: "(opcional)",
    email: "Correo para responderte",
    emailHint: "Solo lo usamos para contestar a esta consulta.",
    topic: "Tema",
    message: "Mensaje",
    messageHint: `Entre ${LIMITS.messageMin} y ${LIMITS.message} caracteres. No incluyas contraseñas, claves ni nombres de servidor reales.`,
    consent: (href) =>
      `He leído la <a href="${href}">información de privacidad del formulario</a> y acepto que se use mi correo y mi mensaje para responder a esta consulta.`,
    required: "obligatorio",
    submit: "Enviar consulta",
    honeypot: "No rellenes este campo",
    errorsTitle: "Revisa estos campos",
    noscript:
      "Este formulario necesita JavaScript para la verificación antispam de Cloudflare Turnstile. Actívalo en tu navegador para poder enviarlo.",
    turnstileLabel: "Comprobación contra el spam",
    unavailable:
      "El formulario no está disponible en este momento. Vuelve a intentarlo más tarde.",
    errors: {
      email: "Escribe un correo válido.",
      name: `El nombre no puede pasar de ${LIMITS.name} caracteres.`,
      topic: "Elige un tema.",
      message: `Escribe un mensaje de entre ${LIMITS.messageMin} y ${LIMITS.message} caracteres.`,
      consent: "Marca la casilla de aceptación para poder enviar la consulta.",
      turnstile: "No se ha podido completar la comprobación contra el spam. Vuelve a intentarlo.",
      rate: "Has enviado varias consultas seguidas. Espera un minuto y vuelve a intentarlo.",
      send: "No se ha podido enviar la consulta. Inténtalo de nuevo más tarde.",
      unavailable: "El formulario no está disponible en este momento. Inténtalo más tarde.",
      request: "La petición no es válida. Recarga la página y vuelve a intentarlo.",
    },
    errorsPageTitle: "Error en el formulario de ayuda",
  },
  en: {
    topicLabels: { app: "Problem with the app", other: "Other question" },
    name: "Name",
    optional: "(optional)",
    email: "Email for our reply",
    emailHint: "We only use it to reply to this message.",
    topic: "Topic",
    message: "Message",
    messageHint: `Between ${LIMITS.messageMin} and ${LIMITS.message} characters. Do not include passwords, keys or real server names.`,
    consent: (href) =>
      `I have read the <a href="${href}">privacy information for this form</a> and agree that my email and message are used to reply to this request.`,
    required: "required",
    submit: "Send message",
    honeypot: "Do not fill in this field",
    errorsTitle: "Check these fields",
    noscript:
      "This form needs JavaScript for the Cloudflare Turnstile anti-spam check. Enable it in your browser to send it.",
    turnstileLabel: "Spam check",
    unavailable:
      "The form is not available right now. Please try again later.",
    errors: {
      email: "Enter a valid email address.",
      name: `The name cannot be longer than ${LIMITS.name} characters.`,
      topic: "Choose a topic.",
      message: `Write a message between ${LIMITS.messageMin} and ${LIMITS.message} characters.`,
      consent: "Tick the consent box to send your message.",
      turnstile: "The spam check could not be completed. Please try again.",
      rate: "You have sent several messages in a row. Wait a minute and try again.",
      send: "Your message could not be sent. Please try again later.",
      unavailable: "The form is not available right now. Please try again later.",
      request: "The request is not valid. Reload the page and try again.",
    },
    errorsPageTitle: "Error in the help form",
  },
};

export const esc = (s) =>
  String(s ?? "").replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");

// Errores de campo, en el orden en que aparecen en el formulario (el resumen sigue ese orden).
const FIELD_ORDER = ["name", "email", "topic", "message", "consent"];
const FIELD_ID = { name: "f-name", email: "f-email", topic: "f-topic", message: "f-message", consent: "f-consent" };

// Correo: una sola @, parte local y dominio con al menos un punto, sin espacios ni controles.
// No pretende cubrir todo RFC 5321: es la comprobación del servidor, que coincide con la del
// navegador (type="email") en los casos normales.
const EMAIL_RE = /^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]{1,64}@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+$/;
// Caracteres de control salvo tabulador y saltos de línea (estos solo se admiten en el mensaje).
const CONTROL = /[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/;

// Normaliza y valida los campos enviados. Devuelve { values, errors } con errors como
// { campo: clave de TEXT[lang].errors }.
export function validateHelp(form) {
  const str = (k) => (typeof form.get(k) === "string" ? form.get(k) : "");
  const values = {
    name: str("name").trim(),
    email: str("email").trim(),
    topic: str("topic"),
    message: str("message").replace(/\r\n?/g, "\n").trim(),
    consent: str("consent") === "yes",
  };
  const errors = {};
  if (values.name.length > LIMITS.name || /[\r\n]/.test(values.name) || CONTROL.test(values.name)) errors.name = "name";
  if (!values.email || values.email.length > LIMITS.email || !EMAIL_RE.test(values.email)) errors.email = "email";
  if (!TOPICS.includes(values.topic)) errors.topic = "topic";
  const len = [...values.message].length;
  if (len < LIMITS.messageMin || len > LIMITS.message || CONTROL.test(values.message)) errors.message = "message";
  if (!values.consent) errors.consent = "consent";
  return { values, errors };
}

// HTML del formulario. siteKey: site key de Turnstile (null = widget no disponible; "" = página
// estática, el worker lo sustituye). errors: { campo: clave } y, opcional, general: clave.
export function renderHelpForm(lang, { siteKey = "", values = {}, errors = {} } = {}) {
  const t = TEXT[lang];
  const v = { name: "", email: "", topic: "", message: "", consent: false, ...values };
  const fieldErr = (k) => (errors[k] ? `<p class="field-error" id="${FIELD_ID[k]}-error"><span class="sr-only">Error: </span>${esc(t.errors[errors[k]])}</p>` : "");
  const describedBy = (k, hint) => {
    const ids = [hint, errors[k] ? `${FIELD_ID[k]}-error` : null].filter(Boolean);
    return ids.length ? ` aria-describedby="${ids.join(" ")}"` : "";
  };
  const invalid = (k) => (errors[k] ? ' aria-invalid="true"' : "");
  const req = `<span class="req" aria-hidden="true">*</span>`;

  const items = FIELD_ORDER.filter((k) => errors[k]).map((k) => `<li><a href="#${FIELD_ID[k]}">${esc(t.errors[errors[k]])}</a></li>`);
  if (errors.general) items.unshift(`<li>${esc(t.errors[errors.general])}</li>`);
  // Resumen de errores: role="alert" para que se anuncie al cargar, y autofocus para que el
  // foco vaya a él (sin JavaScript propio; la CSP no lo permite).
  const summary = items.length
    ? `<div class="error-summary" id="form-errors" role="alert" tabindex="-1" autofocus>
<h2>${esc(t.errorsTitle)}</h2>
<ul>${items.join("")}</ul>
</div>
`
    : "";

  const topicOptions = [`<option value=""${v.topic ? "" : " selected"} disabled>—</option>`]
    .concat(TOPICS.map((k) => `<option value="${k}"${v.topic === k ? " selected" : ""}>${esc(t.topicLabels[k])}</option>`))
    .join("");

  const widget =
    siteKey === null
      ? `<p class="note" role="status">${esc(t.unavailable)}</p>`
      : siteKey === ""
        ? "<!-- turnstile -->"
        : `<div class="turnstile" role="group" aria-label="${esc(t.turnstileLabel)}"><div class="cf-turnstile" data-sitekey="${esc(siteKey)}" data-action="help" data-language="${lang}" data-response-field-name="cf-turnstile-response"></div></div>
<script src="https://challenges.cloudflare.com/turnstile/v0/api.js" async defer></script>
<noscript><p class="note">${esc(t.noscript)}</p></noscript>`;

  return `${FORM_START}
${summary}<form class="help-form" method="post" action="${HELP_PATHS[lang]}" accept-charset="utf-8">
<p class="muted">${lang === "es" ? "Los campos con" : "Fields marked"} ${req}<span class="sr-only">*</span> ${lang === "es" ? "son obligatorios." : "are required."}</p>
<div class="field">
<label for="f-name">${esc(t.name)} <span class="muted">${esc(t.optional)}</span></label>
<input id="f-name" name="name" type="text" autocomplete="name" maxlength="${LIMITS.name}" value="${esc(v.name)}"${invalid("name")}${describedBy("name")}>
${fieldErr("name")}</div>
<div class="field">
<label for="f-email">${esc(t.email)} ${req}<span class="sr-only">(${t.required})</span></label>
<input id="f-email" name="email" type="email" autocomplete="email" required maxlength="${LIMITS.email}" value="${esc(v.email)}"${invalid("email")}${describedBy("email", "f-email-hint")}>
<p class="hint" id="f-email-hint">${esc(t.emailHint)}</p>
${fieldErr("email")}</div>
<div class="field">
<label for="f-topic">${esc(t.topic)} ${req}<span class="sr-only">(${t.required})</span></label>
<select id="f-topic" name="topic" required${invalid("topic")}${describedBy("topic")}>${topicOptions}</select>
${fieldErr("topic")}</div>
<div class="field">
<label for="f-message">${esc(t.message)} ${req}<span class="sr-only">(${t.required})</span></label>
<textarea id="f-message" name="message" rows="8" required minlength="${LIMITS.messageMin}" maxlength="${LIMITS.message}"${invalid("message")}${describedBy("message", "f-message-hint")}>${esc(v.message)}</textarea>
<p class="hint" id="f-message-hint">${esc(t.messageHint)}</p>
${fieldErr("message")}</div>
<div class="hp" aria-hidden="true">
<label for="f-website">${esc(t.honeypot)}</label>
<input id="f-website" name="website" type="text" tabindex="-1" autocomplete="off">
</div>
<div class="field field-check">
<input id="f-consent" name="consent" type="checkbox" value="yes" required${v.consent ? " checked" : ""}${invalid("consent")}${describedBy("consent")}>
<label for="f-consent">${t.consent(PRIVACY_ANCHOR[lang])} ${req}<span class="sr-only">(${t.required})</span></label>
${fieldErr("consent")}</div>
${widget}
<button class="btn" type="submit">${esc(t.submit)}</button>
</form>
${FORM_END}`;
}

// Sustituye el formulario de la página estática por uno nuevo.
export function replaceHelpForm(html, formHtml) {
  const a = html.indexOf(FORM_START);
  const b = html.indexOf(FORM_END);
  if (a < 0 || b < a) throw new Error("La página de ayuda no tiene los marcadores del formulario");
  return html.slice(0, a) + formHtml + html.slice(b + FORM_END.length);
}

// Asunto y cuerpo del correo al equipo. Sin HTML: texto plano.
export function helpEmail(lang, values, meta = {}) {
  const topic = TEXT.es.topicLabels[values.topic];
  const lines = [
    `Tema: ${topic}`,
    `Nombre: ${values.name || "(no indicado)"}`,
    `Correo de respuesta: ${values.email}`,
    `Idioma de la página: ${lang}`,
    meta.date ? `Fecha: ${meta.date}` : null,
    "",
    "Mensaje:",
    values.message,
    "",
    "--",
    "Enviado desde el formulario de ayuda de https://shareon.securecontacts.app.",
    "Responder a este correo contesta a la dirección de respuesta indicada arriba.",
  ].filter((l) => l !== null);
  return { subject: `${SUBJECT_PREFIX} ${topic}`, text: lines.join("\n") };
}
