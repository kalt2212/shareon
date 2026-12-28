// Cargador propio de analítica con consentimiento previo (SC-7 / B4 opción 1).
// Se sirve desde el mismo origen en /assets/analytics-consent.js y solo se incluye en páginas
// distintas del formulario de ayuda y sus confirmaciones.
// Sin decisión previa, con Global Privacy Control o tras rechazar/retirar: no inyecta el script de
// DataBuddy, no hace peticiones a cdn.databuddy.cc ni basket.databuddy.cc y no crea `did`.
(function () {
  "use strict";

  var CONSENT_KEY = "shareon_analytics_consent";
  var OPT_OUT_KEY = "databuddy_opt_out";
  var DISABLED_KEY = "databuddy_disabled";
  var SCRIPT_URL = "https://cdn.databuddy.cc/databuddy.2026-12-21.1.js";
  // Atributos exactos, en orden, del tag fijado con SRI. Se crea con createElement (no con
  // template.innerHTML, que marca el script como iniciado y no lo ejecutaría al insertarlo).
  var SCRIPT_ATTRS = [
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

  var TEXT = {
    es: {
      bannerTitle: "Analítica de visitas de la web pública",
      bannerBody: "Esta web puede medir visitas con DataBuddy solo si das tu consentimiento. No instala cookies de analítica; consulta la ",
      privacyLink: "política de privacidad",
      accept: "Aceptar",
      reject: "Rechazar",
      controlAccept: "Aceptar analítica",
      controlReject: "Retirar consentimiento de analítica",
      gpc: "Analítica desactivada (Global Privacy Control activo)",
    },
    en: {
      bannerTitle: "Public website visit analytics",
      bannerBody: "This website may measure visits with DataBuddy only if you consent. It sets no analytics cookies; see the ",
      privacyLink: "privacy policy",
      accept: "Accept",
      reject: "Reject",
      controlAccept: "Accept analytics",
      controlReject: "Withdraw analytics consent",
      gpc: "Analytics disabled (Global Privacy Control active)",
    },
  };

  var lang = document.documentElement && document.documentElement.lang === "en" ? "en" : "es";
  var t = TEXT[lang];
  var banner = null;
  var toggle = null;
  var scriptLoaded = false;

  function hasGpc() {
    return !!(typeof navigator !== "undefined" && navigator.globalPrivacyControl === true);
  }

  function readDecision() {
    try {
      return localStorage.getItem(CONSENT_KEY);
    } catch (e) {
      return null;
    }
  }

  function saveDecision(value) {
    try {
      localStorage.setItem(CONSENT_KEY, value);
    } catch (e) {
      // Sin almacenamiento, la decisión solo dura en esta página.
    }
  }

  function hasOptOutMarks() {
    try {
      return localStorage.getItem(OPT_OUT_KEY) === "true" || localStorage.getItem(DISABLED_KEY) === "true";
    } catch (e) {
      return false;
    }
  }

  // Solo al pulsar «Aceptar» se borran las marcas de exclusión, antes de inyectar el script.
  function clearOptOutMarks() {
    try {
      localStorage.removeItem(OPT_OUT_KEY);
      localStorage.removeItem(DISABLED_KEY);
    } catch (e) {}
  }

  function clearStorageIds(storage) {
    try {
      for (var i = storage.length - 1; i >= 0; i--) {
        var k = storage.key(i);
        if (k === "did" || k.indexOf("did_") === 0) storage.removeItem(k);
      }
    } catch (e) {
      try { storage.removeItem("did"); } catch (e2) {}
    }
  }

  // Borra los identificadores de localStorage y de sessionStorage (did_session y sus marcas de
  // inicio/timestamp), al retirar o con GPC.
  function clearVisitorKeys() {
    if (typeof localStorage !== "undefined") clearStorageIds(localStorage);
    if (typeof sessionStorage !== "undefined") {
      try {
        sessionStorage.removeItem("did_session");
        sessionStorage.removeItem("did_session_timestamp");
        sessionStorage.removeItem("did_session_start");
      } catch (e) {}
      clearStorageIds(sessionStorage);
    }
  }

  function existingScript() {
    return document.querySelector('script[src="' + SCRIPT_URL + '"]');
  }

  // DataBuddy guarda `databuddy_opt_out`; también usamos `databuddy_disabled` para detener otras
  // pestañas. optIn() borra la preferencia y reactiva la medición.
  function ensureOptIn() {
    if (hasGpc() || readDecision() !== "accept" || hasOptOutMarks()) return;
    if (typeof window.databuddyOptIn === "function") window.databuddyOptIn();
  }

  function onLoad() {
    scriptLoaded = true;
    ensureOptIn();
  }

  function injectScript() {
    if (existingScript()) return false;
    var script = document.createElement("script");
    for (var i = 0; i < SCRIPT_ATTRS.length; i++) {
      script.setAttribute(SCRIPT_ATTRS[i][0], SCRIPT_ATTRS[i][1]);
    }
    script.addEventListener("load", onLoad);
    document.head.appendChild(script);
    return true;
  }

  function makeButton(label, cls) {
    var btn = document.createElement("button");
    btn.type = "button";
    btn.className = cls;
    btn.textContent = label;
    return btn;
  }

  function hideBanner() {
    if (banner && banner.parentNode) banner.parentNode.removeChild(banner);
    banner = null;
  }

  function showBanner(focus) {
    if (!banner) {
      banner = document.createElement("div");
      banner.id = "analytics-consent";
      banner.setAttribute("role", "region");
      banner.setAttribute("aria-label", t.bannerTitle);
      banner.setAttribute("tabindex", "-1");

      var p = document.createElement("p");
      p.appendChild(document.createTextNode(t.bannerBody));
      var link = document.createElement("a");
      link.href = lang === "en" ? "/en/privacy" : "/privacidad";
      link.textContent = t.privacyLink;
      p.appendChild(link);
      p.appendChild(document.createTextNode("."));
      banner.appendChild(p);

      var actions = document.createElement("div");
      actions.id = "analytics-consent-actions";
      // Ambos botones con el mismo nivel de visibilidad y sin casillas premarcadas.
      var accept = makeButton(t.accept, "consent-choice");
      var reject = makeButton(t.reject, "consent-choice");
      accept.addEventListener("click", function () { applyAccept(); });
      reject.addEventListener("click", function () { applyReject(); });
      actions.appendChild(accept);
      actions.appendChild(reject);
      banner.appendChild(actions);

      if (document.body) document.body.prepend(banner);
    }
    // Al reabrir desde el botón permanente del pie, el aviso aparece al principio y recibe el foco.
    if (focus && banner.focus) banner.focus();
  }

  function syncToggle() {
    if (!toggle) return;
    if (hasGpc()) {
      toggle.textContent = t.gpc;
      toggle.disabled = true;
      toggle.setAttribute("aria-disabled", "true");
      return;
    }
    toggle.disabled = false;
    toggle.removeAttribute("aria-disabled");
    toggle.textContent = readDecision() === "accept" && !hasOptOutMarks() ? t.controlReject : t.controlAccept;
  }

  function applyAccept() {
    if (hasGpc()) return;
    saveDecision("accept");
    clearOptOutMarks();
    // Llamar siempre a databuddyOptIn() si existe: una exclusión tardía de la carga anterior
    // también pudo fijar window.databuddyOptedOut / window.databuddyDisabled, no solo marcas en
    // localStorage. Se hace antes de inyectar; injectScript() sale si la etiqueta sigue puesta.
    if (typeof window.databuddyOptIn === "function") window.databuddyOptIn();
    hideBanner();
    syncToggle();
    injectScript();
  }

  function applyReject() {
    // Al retirar el consentimiento se notifica una última vez a DataBuddy (con el identificador).
    if (typeof window.databuddyOptOut === "function") window.databuddyOptOut();
    clearVisitorKeys();
    var did = null;
    try {
      did = localStorage.getItem("did");
    } catch (e) {
      did = null;
    }
    window.__shareonAnalyticsDidCleared = did === null;
    // Quitar la etiqueta evita que una carga en vuelo (red lenta) termine midiendo.
    var script = existingScript();
    if (script && script.parentNode) script.parentNode.removeChild(script);
    scriptLoaded = false;
    // Marcas locales de exclusión para detener también otras pestañas.
    try {
      localStorage.setItem(OPT_OUT_KEY, "true");
      localStorage.setItem(DISABLED_KEY, "true");
    } catch (e) {}
    saveDecision("reject");
    hideBanner();
    syncToggle();
  }

  // Enlace o botón permanente para cambiar la decisión en todas las páginas donde corre el cargador.
  toggle = makeButton(t.controlAccept, "consent-toggle");
  toggle.id = "analytics-consent-toggle";
  toggle.addEventListener("click", function () {
    if (hasGpc()) return;
    if (readDecision() === "accept" && !hasOptOutMarks()) applyReject();
    else showBanner(true);
  });
  var footer = document.querySelector("footer.site-foot");
  if (footer && footer.appendChild) footer.appendChild(toggle);
  else if (document.body) document.body.appendChild(toggle);

  if (hasGpc()) {
    // GPC manda: ni aviso ni botón de aceptar ni carga ni peticiones; limpia did y did_* previos.
    clearVisitorKeys();
    syncToggle();
    return;
  }

  var decision = readDecision();
  if (decision === "accept") {
    // Si otra vía dejó marcas de exclusión, no se limpian ni se mide sin «Aceptar» explícito.
    if (!hasOptOutMarks()) injectScript();
  } else if (decision !== "reject") {
    showBanner(false);
  }
  syncToggle();
})();
