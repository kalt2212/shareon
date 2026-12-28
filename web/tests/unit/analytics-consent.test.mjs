// Pruebas del cargador con consentimiento previo (src/analytics-consent.js), sin navegador:
// simula el DOM mínimo, localStorage, navigator.globalPrivacyControl y los efectos de DataBuddy.
// La prueba en navegador real está en tests/browser/analytics-consent.mjs (se ejecuta aparte).
// Ejecutar: npm test
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import vm from "node:vm";

const root = join(dirname(fileURLToPath(import.meta.url)), "..", "..");
const SOURCE = readFileSync(join(root, "src", "analytics-consent.js"), "utf8");
const SCRIPT_URL = "https://cdn.databuddy.cc/databuddy.2026-12-21.1.js";
const SRI = "sha384-tR1a/zcwFG74P3ZAHCfx/BBSfiv39wKl6l8JUQQctHRhGnjv/wL54ympEh+3TrIN";
const STRIP = ["gclid", "gbraid", "wbraid", "fbclid", "msclkid", "ttclid", "twclid", "li_fat_id"];
const EXPECTED_ATTRS = [
  ["src", SCRIPT_URL],
  ["data-client-id", "aeead2ab-06a6-4ca5-a16c-226bef28ccd9"],
  ["data-track-web-vitals", "true"],
  ["data-track-outgoing-links", "true"],
  ["data-track-interactions", "false"],
  ["data-strip-params", JSON.stringify(STRIP)],
  ["integrity", SRI],
  ["crossorigin", "anonymous"],
  ["async", ""],
];

function makeElement(tag, state) {
  const attrs = new Map();
  const listeners = new Map();
  return {
    tagName: tag.toUpperCase(),
    parentNode: null,
    children: [],
    textContent: "",
    className: "",
    type: "",
    href: "",
    id: "",
    disabled: false,
    setAttribute(k, v) { attrs.set(k, String(v)); },
    getAttribute(k) { return attrs.has(k) ? attrs.get(k) : null; },
    removeAttribute(k) { attrs.delete(k); },
    appendChild(child) { child.parentNode = this; this.children.push(child); return child; },
    removeChild(child) {
      this.children = this.children.filter((c) => c !== child);
      child.parentNode = null;
      return child;
    },
    prepend(child) { return this.appendChild(child); },
    addEventListener(k, fn) { if (!listeners.has(k)) listeners.set(k, []); listeners.get(k).push(fn); },
    fire(k) { for (const fn of listeners.get(k) ?? []) fn(); },
    click() { this.fire("click"); },
    focus() { state.focused = this; },
    attributePairs() { return [...attrs.entries()]; },
  };
}

function storageMock(initial = {}) {
  const store = new Map(Object.entries(initial));
  return {
    get length() { return store.size; },
    key(i) { return [...store.keys()][i] ?? null; },
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => store.set(k, String(v)),
    removeItem: (k) => store.delete(k),
  };
}

function env({ gpc = false, lang = "es", stored = {}, session = {}, deferLoad = false } = {}) {
  const state = { requests: [], scriptTags: [], optOutCalls: 0, optInCalls: 0, focused: null, deferLoad };
  const localStorage = storageMock(stored);
  const sessionStorage = storageMock(session);
  const document = {
    documentElement: { lang },
    head: makeElement("head", state),
    body: makeElement("body", state),
    createElement: (tag) => makeElement(tag, state),
    createTextNode: (text) => ({ textContent: text }),
    querySelector(selector) {
      const m = selector.match(/^script\[src="([^"]+)"\]$/);
      if (m) return state.scriptTags.find((s) => s.getAttribute("src") === m[1]) ?? null;
      if (selector === "footer.site-foot") return document.footer;
      return null;
    },
  };
  document.footer = makeElement("footer", state);
  document.body.appendChild(document.footer);

  // Al insertar el script fijado con createElement, simula su carga y los efectos de DataBuddy.
  document.head.appendChild = function (child) {
    child.parentNode = document.head;
    document.head.children.push(child);
    if (child.tagName === "SCRIPT" && child.getAttribute("src") === SCRIPT_URL) {
      state.scriptTags.push(child);
      state.requests.push({ host: "cdn.databuddy.cc", path: "/databuddy.2026-12-21.1.js" });
      const finishLoad = () => {
        // El tracker real respeta las marcas de exclusión aunque la carga ya estuviera en vuelo.
        if (localStorage.getItem("databuddy_opt_out") === "true" || localStorage.getItem("databuddy_disabled") === "true") {
          // La carga tardía del script repite withdraw()/optOut() y fija las variables de window.
          if (typeof state.window.databuddyOptOut === "function") state.window.databuddyOptOut();
          child.fire("load");
          return;
        }
        localStorage.setItem("did", "anon_prueba");
        localStorage.setItem("did_profile", "perfil_prueba");
        sessionStorage.setItem("did_session", "sesion_prueba");
        sessionStorage.setItem("did_session_timestamp", "123456");
        sessionStorage.setItem("did_session_start", "123400");
        state.requests.push({ host: "basket.databuddy.cc", path: "/event" });
        child.fire("load");
      };
      state.window.databuddyOptOut = () => {
        state.optOutCalls++;
        state.window.databuddyOptedOut = true;
        state.window.databuddyDisabled = true;
        localStorage.setItem("databuddy_opt_out", "true");
        localStorage.removeItem("did");
        localStorage.removeItem("did_profile");
        sessionStorage.removeItem("did_session");
        sessionStorage.removeItem("did_session_timestamp");
        sessionStorage.removeItem("did_session_start");
        state.requests.push({ host: "basket.databuddy.cc", path: "/opt-out" });
      };
      state.window.databuddyOptIn = () => {
        state.optInCalls++;
        state.window.databuddyOptedOut = false;
        state.window.databuddyDisabled = false;
        localStorage.removeItem("databuddy_opt_out");
        localStorage.setItem("did", "anon_prueba");
      };
      if (state.deferLoad) state.pendingLoad = finishLoad;
      else finishLoad();
    }
    return child;
  };
  document.head.removeChild = function (child) {
    state.removedScripts = (state.removedScripts ?? 0) + 1;
    document.head.children = document.head.children.filter((c) => c !== child);
    child.parentNode = null;
    state.scriptTags = state.scriptTags.filter((s) => s !== child);
    return child;
  };

  const context = { document, localStorage, sessionStorage, navigator: { globalPrivacyControl: gpc }, console };
  context.window = context;
  state.window = context;
  state.document = document;
  state.localStorage = localStorage;
  state.sessionStorage = sessionStorage;
  state.banner = () => document.body.children.find((c) => c.id === "analytics-consent") ?? null;
  state.toggle = () => document.footer.children.find((c) => c.id === "analytics-consent-toggle") ?? null;
  state.run = () => vm.runInNewContext(SOURCE, context, { filename: "analytics-consent.js" });
  return state;
}

const buttons = (banner) => banner.children.find((c) => c.id === "analytics-consent-actions").children;
const didKeys = (s) => [s.localStorage, s.sessionStorage]
  .flatMap((store) => Array.from({ length: store.length }, (_, i) => store.key(i)))
  .filter((k) => k === "did" || k.indexOf("did_") === 0);

test("sin decidir: aviso con Aceptar y Rechazar al mismo nivel, sin script, sin did ni peticiones", () => {
  const s = env();
  s.run();
  const b = s.banner();
  assert.ok(b, "aviso visible");
  const [accept, reject] = buttons(b);
  assert.equal(accept.textContent, "Aceptar");
  assert.equal(reject.textContent, "Rechazar");
  assert.equal(accept.className, reject.className, "misma visibilidad y nivel");
  assert.equal(accept.tagName, "BUTTON");
  assert.equal(reject.tagName, "BUTTON");
  assert.equal(buttons(b).filter((c) => c.tagName === "INPUT").length, 0, "sin casillas premarcadas");
  assert.ok(s.toggle(), "control permanente presente");
  assert.equal(s.scriptTags.length, 0);
  assert.deepEqual(s.requests, []);
  assert.equal(s.localStorage.getItem("did"), null);
  assert.equal(s.localStorage.getItem("shareon_analytics_consent"), null);
});

test("aceptar: crea el script con createElement y todos los atributos exactos antes de appendChild", () => {
  const s = env();
  s.run();
  buttons(s.banner())[0].click();
  assert.equal(s.localStorage.getItem("shareon_analytics_consent"), "accept");
  assert.equal(s.localStorage.getItem("databuddy_opt_out"), null);
  assert.equal(s.localStorage.getItem("databuddy_disabled"), null);
  assert.equal(s.banner(), null);
  assert.equal(s.scriptTags.length, 1);
  assert.deepEqual(s.scriptTags[0].attributePairs(), EXPECTED_ATTRS);
  assert.equal(s.optInCalls, 1, "optIn en el evento load");
  assert.equal(s.localStorage.getItem("did"), "anon_prueba");
  assert.equal(s.requests.filter((r) => r.host === "basket.databuddy.cc" && r.path === "/opt-out").length, 0);
  assert.match(s.toggle().textContent, /Retirar consentimiento/);
});

test("rechazar: sin script, sin did y sin peticiones; el control permanente devuelve el foco al aviso", () => {
  const s = env();
  s.run();
  buttons(s.banner())[1].click();
  assert.equal(s.localStorage.getItem("shareon_analytics_consent"), "reject");
  assert.equal(s.scriptTags.length, 0);
  assert.deepEqual(s.requests, []);
  assert.equal(s.localStorage.getItem("did"), null);
  assert.match(s.toggle().textContent, /Aceptar analítica/);
  s.toggle().click();
  assert.ok(s.banner(), "vuelve el aviso para decidir expresamente");
  assert.equal(s.focused, s.banner(), "el foco lleva al aviso al reabrirlo");
  assert.equal(s.scriptTags.length, 0);
  assert.equal(s.localStorage.getItem("did"), null);
  buttons(s.banner())[0].click();
  assert.deepEqual(s.scriptTags[0].attributePairs(), EXPECTED_ATTRS);
});

test("retirar: optOut, borra did y did_*, quita la etiqueta y guarda ambas marcas de exclusión", () => {
  const s = env();
  s.run();
  buttons(s.banner())[0].click();
  s.toggle().click();
  assert.equal(s.optOutCalls, 1);
  assert.equal(s.localStorage.getItem("shareon_analytics_consent"), "reject");
  assert.equal(s.localStorage.getItem("databuddy_opt_out"), "true");
  assert.equal(s.localStorage.getItem("databuddy_disabled"), "true");
  assert.deepEqual(didKeys(s), []);
  assert.equal(s.sessionStorage.getItem("did_session"), null);
  assert.equal(s.sessionStorage.getItem("did_session_timestamp"), null);
  assert.equal(s.sessionStorage.getItem("did_session_start"), null);
  assert.equal(s.window.__shareonAnalyticsDidCleared, true);
  assert.equal(s.scriptTags.length, 0, "se elimina la etiqueta al retirar");
  assert.equal(s.requests.filter((r) => r.host === "cdn.databuddy.cc").length, 1, "no recarga el script");
  assert.equal(s.requests.filter((r) => r.host === "basket.databuddy.cc" && r.path === "/opt-out").length, 1, "última notificación /opt-out");
  assert.equal(s.requests.filter((r) => r.path === "/event").length, 1, "ningún evento nuevo tras retirar");
  assert.equal(s.banner(), null);
  assert.match(s.toggle().textContent, /Aceptar analítica/);

  // Re-aceptar: se borran las marcas antes de inyectar y se reactiva con optIn().
  s.toggle().click();
  assert.equal(s.focused, s.banner());
  buttons(s.banner())[0].click();
  assert.equal(s.localStorage.getItem("databuddy_opt_out"), null);
  assert.equal(s.localStorage.getItem("databuddy_disabled"), null);
  assert.ok(s.optInCalls >= 2, "optIn al reaceptar");
  assert.equal(s.localStorage.getItem("did"), "anon_prueba");
  assert.equal(s.scriptTags.length, 1);
  assert.deepEqual(s.scriptTags[0].attributePairs(), EXPECTED_ATTRS);
});

test("retirar justo tras aceptar con red lenta: quita la etiqueta, no aparece did ni se envían eventos", () => {
  const s = env({ deferLoad: true });
  s.run();
  buttons(s.banner())[0].click();
  assert.equal(s.scriptTags.length, 1);
  assert.equal(s.localStorage.getItem("did"), null, "aún no ha cargado");
  s.toggle().click();
  assert.equal(s.scriptTags.length, 0, "etiqueta eliminada antes de que cargue");
  assert.equal(s.localStorage.getItem("did"), null);
  assert.deepEqual(didKeys(s), []);
  assert.equal(s.localStorage.getItem("databuddy_opt_out"), "true");
  assert.equal(s.localStorage.getItem("databuddy_disabled"), "true");
  assert.equal(s.requests.filter((r) => r.path === "/event").length, 0, "sin eventos");
  // Simula que la petición en vuelo termina después de retirar: no debe medir.
  s.pendingLoad();
  assert.equal(s.requests.filter((r) => r.path === "/event").length, 0, "la carga en vuelo no mide");
  assert.equal(s.scriptTags.length, 0);
  // Aceptar otra vez antes de que cargue el script -> limpia marcas, inyecta y reactiva.
  s.toggle().click();
  buttons(s.banner())[0].click();
  assert.equal(s.localStorage.getItem("databuddy_opt_out"), null);
  assert.equal(s.localStorage.getItem("databuddy_disabled"), null);
  assert.equal(s.scriptTags.length, 1);
  assert.deepEqual(s.scriptTags[0].attributePairs(), EXPECTED_ATTRS);
});

test("re-aceptar tras carga tardía que repitió optOut: llama siempre a optIn y limpia window", () => {
  const s = env({ deferLoad: true });
  s.run();
  buttons(s.banner())[0].click();
  s.toggle().click();
  assert.equal(s.scriptTags.length, 0);
  assert.equal(s.window.databuddyOptedOut, true);
  assert.equal(s.window.databuddyDisabled, true);
  // La carga en vuelo llega tarde y el script de DataBuddy repite withdraw()/optOut().
  s.pendingLoad();
  assert.equal(s.optOutCalls, 2);
  assert.equal(s.window.databuddyOptedOut, true);
  assert.equal(s.window.databuddyDisabled, true);
  assert.equal(s.requests.filter((r) => r.path === "/event").length, 0);

  // Aceptar otra vez: optIn() se llama siempre aunque no hubiera etiqueta, limpiando las dos
  // variables de window antes de inyectar el nuevo script.
  const optInsBefore = s.optInCalls;
  s.toggle().click();
  buttons(s.banner())[0].click();
  assert.equal(s.optInCalls, optInsBefore + 1, "optIn llamado siempre en accept()");
  assert.equal(s.window.databuddyOptedOut, false);
  assert.equal(s.window.databuddyDisabled, false);
  assert.equal(s.localStorage.getItem("databuddy_opt_out"), null);
  assert.equal(s.localStorage.getItem("databuddy_disabled"), null);
  assert.equal(s.scriptTags.length, 1);
  assert.deepEqual(s.scriptTags[0].attributePairs(), EXPECTED_ATTRS);
  assert.equal(s.localStorage.getItem("did"), "anon_prueba");
});

test("GPC con aceptación previa: limpia did y did_*, sin aviso aceptable ni peticiones", () => {
  const s = env({
    gpc: true,
    stored: {
      shareon_analytics_consent: "accept",
      did: "anon_previo",
      did_session: "sesion_previa",
      did_params: "x",
    },
    session: {
      did_session: "sesion_previa",
      did_session_timestamp: "123456",
      did_session_start: "123400",
    },
  });
  s.run();
  assert.equal(s.banner(), null, "sin panel con botón Aceptar");
  assert.equal(s.toggle().disabled, true);
  assert.match(s.toggle().textContent, /Global Privacy Control/);
  assert.equal(s.scriptTags.length, 0);
  assert.deepEqual(s.requests, []);
  assert.deepEqual(didKeys(s), []);
});

test("carga normal con accept y marcas de exclusión: no limpia marcas ni mide sin «Aceptar» explícito", () => {
  const s = env({
    stored: {
      shareon_analytics_consent: "accept",
      databuddy_opt_out: "true",
      databuddy_disabled: "true",
    },
  });
  s.run();
  assert.equal(s.scriptTags.length, 0, "no inyecta el script");
  assert.deepEqual(s.requests, []);
  assert.equal(s.localStorage.getItem("databuddy_opt_out"), "true", "no borra la marca");
  assert.equal(s.localStorage.getItem("databuddy_disabled"), "true", "no borra la marca");
  assert.match(s.toggle().textContent, /Aceptar analítica/);
  s.toggle().click();
  buttons(s.banner())[0].click();
  assert.equal(s.localStorage.getItem("databuddy_opt_out"), null);
  assert.equal(s.localStorage.getItem("databuddy_disabled"), null);
  assert.equal(s.scriptTags.length, 1);
  assert.deepEqual(s.scriptTags[0].attributePairs(), EXPECTED_ATTRS);
});

test("decisión previa y language: aceptado carga al entrar, rechazado no carga, EN usa sus textos", () => {
  const accepted = env({ stored: { shareon_analytics_consent: "accept" } });
  accepted.run();
  assert.equal(accepted.banner(), null);
  assert.deepEqual(accepted.scriptTags[0].attributePairs(), EXPECTED_ATTRS);
  assert.equal(accepted.optInCalls, 1);
  assert.match(accepted.toggle().textContent, /Retirar consentimiento/);

  const rejected = env({ stored: { shareon_analytics_consent: "reject" } });
  rejected.run();
  assert.equal(rejected.banner(), null);
  assert.equal(rejected.scriptTags.length, 0);
  assert.deepEqual(rejected.requests, []);

  const en = env({ lang: "en" });
  en.run();
  const [accept, reject] = buttons(en.banner());
  assert.equal(accept.textContent, "Accept");
  assert.equal(reject.textContent, "Reject");
  assert.match(en.toggle().textContent, /Accept analytics/);
});
