// Prueba en navegador real (Google Chrome headless vía CDP, sin dependencias npm).
// Requiere `npm run dev` en marcha y Chrome instalado (CHROME_BIN o /Applications/Google Chrome.app).
// Con ANALYTICS_ENABLED apagado recorre todas las páginas y comprueba que no hay aviso, almacenamiento
// ni peticiones a terceros (salvo Turnstile en el formulario de ayuda).
// Uso: BASE_URL=http://127.0.0.1:8797 node tests/browser/analytics-consent.mjs
// No forma parte de `npm test`: comprueba CSP, ejecución real del cargador y tráfico de red.
import { spawn } from "node:child_process";
import assert from "node:assert/strict";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { ANALYTICS_ENABLED } from "../../site.config.mjs";

const BASE = (process.env.BASE_URL ?? "http://127.0.0.1:8797").replace(/\/$/, "");
const CHROME = process.env.CHROME_BIN ?? "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
const SCRIPT_URL = "https://cdn.databuddy.cc/databuddy.2026-12-21.1.js";
const SRI = "sha384-tR1a/zcwFG74P3ZAHCfx/BBSfiv39wKl6l8JUQQctHRhGnjv/wL54ympEh+3TrIN";
const STRIP = ["gclid", "gbraid", "wbraid", "fbclid", "msclkid", "ttclid", "twclid", "li_fat_id"];
const profile = mkdtempSync(join(tmpdir(), "shareon-browser-"));
let chrome;
let ws;

function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }

async function waitFor(fn, label, timeout = 15000) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    if (await fn()) return;
    await sleep(100);
  }
  throw new Error(`Tiempo agotado esperando: ${label}`);
}

async function launchChrome() {
  chrome = spawn(CHROME, [
    "--headless=new",
    "--disable-gpu",
    "--no-first-run",
    "--no-default-browser-check",
    "--disable-background-networking",
    "--enable-blink-features=GlobalPrivacyControl",
    "--user-data-dir=" + profile,
    "--remote-debugging-port=0",
    "--remote-debugging-address=127.0.0.1",
    "about:blank",
  ], { stdio: ["ignore", "ignore", "pipe"] });
  let stderr = "";
  chrome.stderr.on("data", (d) => { stderr += d.toString(); });
  const m = await waitFor(() => stderr.match(/DevTools listening on (ws:\/\/\S+)/), "DevTools", 20000)
    .then(() => stderr.match(/DevTools listening on (ws:\/\/\S+)/));
  const browserWs = m[1];
  const port = new URL(browserWs).port;
  const res = await fetch(`http://127.0.0.1:${port}/json/new?about:blank`, { method: "PUT" });
  const target = await res.json();
  return target.webSocketDebuggerUrl;
}

async function cdpConnect(url) {
  ws = new WebSocket(url);
  await new Promise((resolve, reject) => {
    ws.addEventListener("open", resolve, { once: true });
    ws.addEventListener("error", reject, { once: true });
  });
  let id = 0;
  const pending = new Map();
  const listeners = new Map();
  ws.addEventListener("message", (evt) => {
    const msg = JSON.parse(evt.data);
    if (msg.id && pending.has(msg.id)) {
      const { resolve, reject } = pending.get(msg.id);
      pending.delete(msg.id);
      if (msg.error) reject(new Error(msg.error.message));
      else resolve(msg.result);
    } else if (msg.method) {
      for (const fn of listeners.get(msg.method) ?? []) fn(msg.params);
    }
  });
  return {
    send(method, params = {}) {
      const n = ++id;
      return new Promise((resolve, reject) => {
        pending.set(n, { resolve, reject });
        ws.send(JSON.stringify({ id: n, method, params }));
      });
    },
    on(method, fn) {
      if (!listeners.has(method)) listeners.set(method, []);
      listeners.get(method).push(fn);
    },
  };
}

tour: try {
  const c = await cdpConnect(await launchChrome());
  const requests = [];
  const failed = [];
  const cspErrors = [];
  const headers = new Map();
  c.on("Network.requestWillBeSent", (p) => requests.push({ url: p.request.url, id: p.requestId }));
  c.on("Network.responseReceived", (p) => {
    headers.set(p.response.url, p.response.headers);
    if (p.response.status >= 400) failed.push(`${p.response.status} ${p.response.url}`);
  });
  c.on("Network.loadingFailed", (p) => failed.push(`fallo ${p.type}: ${p.requestId}`));
  c.on("Log.entryAdded", (p) => {
    if (/content security policy|csp/i.test(p.entry.text)) cspErrors.push(p.entry.text);
  });
  c.on("Runtime.exceptionThrown", (p) => failed.push(`JS: ${p.exceptionDetails.text}`));

  await c.send("Page.enable");
  await c.send("Runtime.enable");
  await c.send("Network.enable");
  await c.send("Log.enable");

  const evalJS = async (expression) => {
    const r = await c.send("Runtime.evaluate", { expression, returnByValue: true, awaitPromise: true });
    if (r.exceptionDetails) throw new Error(`eval: ${r.exceptionDetails.text}`);
    return r.result.value;
  };
  const goto = async (url) => {
    await c.send("Page.navigate", { url });
    await waitFor(() => evalJS("document.readyState === 'complete'"), `carga ${url}`);
    await sleep(300);
  };
  const reset = () => { requests.length = 0; failed.length = 0; cspErrors.length = 0; headers.clear(); };
  const cdn = () => requests.filter((r) => r.url.startsWith("https://cdn.databuddy.cc") || r.url.startsWith("https://basket.databuddy.cc"));
  const bannerButtons = `(() => [...document.querySelectorAll('#analytics-consent-actions button')].map(b => b.textContent))()`;

  if (!ANALYTICS_ENABLED) {
    const PATHS = ["/", "/sincronizar-android-nas-smb", "/en/sync-android-nas-smb", "/para-it", "/seguridad", "/protocolos", "/cambios", "/privacidad", "/ayuda", "/ayuda/enviada", "/no-existe",
      "/en/", "/en/for-it", "/en/security", "/en/protocols", "/en/changelog", "/en/privacy", "/en/help", "/en/help/sent"];
    for (const p of PATHS) {
      reset();
      await goto(BASE + p);
      await sleep(1000);
      const help = p === "/ayuda" || p === "/en/help";
      assert.ok(requests.some((r) => r.url === BASE + p), `página cargada: ${p}`);
      const outside = requests.map((r) => r.url).filter((u) => /^(https?|wss?):/.test(u) && new URL(u).origin !== new URL(BASE).origin);
      const unexpected = outside.filter((u) => !(help && new URL(u).origin === "https://challenges.cloudflare.com"));
      assert.deepEqual(unexpected, [], `peticiones a terceros en ${p}`);
      if (help) assert.ok(outside.length > 0, `Turnstile en ${p}`);
      assert.equal(await evalJS("!!document.querySelector('#analytics-consent, #analytics-consent-toggle')"), false, p);
      assert.equal(await evalJS("localStorage.length + sessionStorage.length"), 0, `almacenamiento en ${p}`);
      assert.equal(await evalJS("document.cookie"), "", `cookies en ${p}`);
      const main = Object.entries(headers.get(BASE + p)).find(([k]) => k.toLowerCase() === "content-security-policy")[1];
      assert.doesNotMatch(main, /databuddy|analytics-consent/, p);
      assert.ok(main.includes(help ? "script-src https://challenges.cloudflare.com;" : "script-src 'none';"), p);
      assert.deepEqual(cspErrors, [], `violaciones de CSP en ${p}`);
      console.log(`ok ${p}: ${help ? "solo Turnstile" : "sin peticiones a terceros"}, sin aviso ni almacenamiento`);
    }
    console.log(`OK: analítica apagada en ${PATHS.length} páginas`);
    break tour;
  }

  // 1. Sin decidir: CSP3 válida, aviso visible, sin script/did/tráfico.
  reset();
  await goto(BASE + "/");
  const realCsp = [...headers.values()].map((h) => h["content-security-policy"] ?? h["Content-Security-Policy"]).find(Boolean);
  assert.ok(realCsp && realCsp.includes(`script-src ${SCRIPT_URL} ${BASE}/assets/analytics-consent.js;`), "CSP general con url.origin del cargador");
  assert.equal(await evalJS("document.querySelectorAll('script[src*=\"databuddy\"]').length"), 0);
  assert.ok(await evalJS("!!document.querySelector('#analytics-consent')"), "aviso visible");
  assert.deepEqual(await evalJS(bannerButtons), ["Aceptar", "Rechazar"]);
  assert.equal(await evalJS("document.querySelectorAll('#analytics-consent input[type=checkbox]').length"), 0);
  assert.equal(await evalJS("localStorage.getItem('did')"), null);
  assert.equal(await evalJS("!!document.querySelector('#analytics-consent-toggle')"), true);
  assert.deepEqual(cdn(), [], "sin peticiones antes de aceptar");
  console.log("ok 1 - sin decidir: aviso, CSP válida, sin did ni tráfico");

  // 2. Rechazar: sin script ni did; reabrir desde el pie lleva el foco al aviso.
  await evalJS("[...document.querySelectorAll('#analytics-consent-actions button')].find(b => b.textContent === 'Rechazar').click()");
  assert.equal(await evalJS("localStorage.getItem('shareon_analytics_consent')"), "reject");
  assert.equal(await evalJS("document.querySelectorAll('script[src*=\"databuddy\"]').length"), 0);
  assert.equal(await evalJS("localStorage.getItem('did')"), null);
  assert.deepEqual(cdn(), []);
  await evalJS("document.querySelector('#analytics-consent-toggle').click()");
  assert.equal(await evalJS("document.activeElement.id"), "analytics-consent", "foco al aviso al reabrirlo");
  console.log("ok 2 - rechazar y foco al reabrir el aviso");

  // 3. Aceptar: el navegador ejecuta el script creado con createElement y carga el fichero SRI.
  reset();
  await evalJS("[...document.querySelectorAll('#analytics-consent-actions button')].find(b => b.textContent === 'Aceptar').click()");
  await waitFor(() => evalJS("!!localStorage.getItem('did')"), "did tras aceptar");
  assert.equal(await evalJS("localStorage.getItem('shareon_analytics_consent')"), "accept");
  const attrs = await evalJS(`(() => {
    const s = document.querySelector('script[src="${SCRIPT_URL}"]');
    if (!s) return null;
    return [...s.attributes].map(a => [a.name, a.value]);
  })()`);
  assert.ok(attrs, "script inyectado en el DOM");
  assert.deepEqual(attrs, [
    ["src", SCRIPT_URL],
    ["data-client-id", "aeead2ab-06a6-4ca5-a16c-226bef28ccd9"],
    ["data-track-web-vitals", "true"],
    ["data-track-outgoing-links", "true"],
    ["data-track-interactions", "false"],
    ["data-strip-params", JSON.stringify(STRIP)],
    ["integrity", SRI],
    ["crossorigin", "anonymous"],
    ["async", ""],
  ]);
  assert.ok(requests.some((r) => r.url === SCRIPT_URL), "petición real al CDN");
  assert.deepEqual(cspErrors, [], "sin violaciones de CSP");
  console.log("ok 3 - aceptar: script ejecutado con SRI y did creado");

  // 4. Retirar: optOut, did/did_* borrados, etiqueta eliminada, marcas guardadas, sola /opt-out.
  reset();
  await evalJS("document.querySelector('#analytics-consent-toggle').click()");
  assert.equal(await evalJS("localStorage.getItem('shareon_analytics_consent')"), "reject");
  assert.equal(await evalJS("localStorage.getItem('did')"), null);
  assert.equal(await evalJS("localStorage.getItem('databuddy_opt_out')"), "true");
  assert.equal(await evalJS("localStorage.getItem('databuddy_disabled')"), "true");
  assert.equal(await evalJS("Object.keys(localStorage).filter(k => k === 'did' || k.startsWith('did_')).length"), 0);
  assert.equal(await evalJS("Object.keys(sessionStorage).filter(k => k === 'did' || k.startsWith('did_')).length"), 0);
  assert.equal(await evalJS(`document.querySelectorAll('script[src="${SCRIPT_URL}"]').length`), 0, "etiqueta eliminada");
  assert.equal(requests.filter((r) => r.url === SCRIPT_URL).length, 0, "no recarga el script");
  assert.ok(requests.some((r) => r.url.includes("basket.databuddy.cc") && r.url.includes("/opt-out")), "última notificación /opt-out");
  console.log("ok 4 - retirar: optOut, did borrado, etiqueta eliminada y marcas guardadas");

  // 5. Re-aceptar: borra ambas marcas antes de inyectar y reactiva con optIn.
  await evalJS("document.querySelector('#analytics-consent-toggle').click()");
  assert.equal(await evalJS("document.activeElement.id"), "analytics-consent");
  await evalJS("[...document.querySelectorAll('#analytics-consent-actions button')].find(b => b.textContent === 'Aceptar').click()");
  assert.equal(await evalJS("localStorage.getItem('databuddy_opt_out')"), null);
  assert.equal(await evalJS("localStorage.getItem('databuddy_disabled')"), null);
  await waitFor(() => evalJS("!!localStorage.getItem('did')"), "did al reaceptar");
  assert.equal(await evalJS(`document.querySelectorAll('script[src="${SCRIPT_URL}"]').length`), 1);
  assert.deepEqual(cspErrors, []);
  console.log("ok 5 - reaceptar: borra las marcas, optIn y reactiva");

  // 6. GPC activo con aceptación previa: limpia did y did_*, sin aviso aceptable ni tráfico.
  await evalJS("localStorage.setItem('did', 'anon_previo'); localStorage.setItem('shareon_analytics_consent', 'accept'); sessionStorage.setItem('did_session', 'sesion_previa'); sessionStorage.setItem('did_session_timestamp', '123456'); sessionStorage.setItem('did_session_start', '123400');");
  // Espera a que se envíe cualquier recibo /opt-in diferido del paso anterior antes de medir GPC.
  await sleep(1500);
  // Chrome headless no propaga Sec-GPC:1 a navigator.globalPrivacyControl, así que se inyecta la
  // señal del navegador con GPC antes de cargar la página (es lo que lee el cargador).
  await c.send("Network.setExtraHTTPHeaders", { headers: { "Sec-GPC": "1" } });
  const { identifier } = await c.send("Page.addScriptToEvaluateOnNewDocument", {
    source: "Object.defineProperty(navigator, 'globalPrivacyControl', { get: () => true, configurable: true });",
  });
  reset();
  await goto(BASE + "/?gpc=1");
  assert.equal(await evalJS("navigator.globalPrivacyControl"), true);
  assert.equal(await evalJS("!!document.querySelector('#analytics-consent')"), false);
  assert.equal(await evalJS("document.querySelectorAll('script[src*=\"databuddy\"]').length"), 0);
  assert.equal(await evalJS("localStorage.getItem('did')"), null);
  assert.equal(await evalJS("Object.keys(localStorage).filter(k => k === 'did' || k.startsWith('did_')).length"), 0);
  assert.equal(await evalJS("Object.keys(sessionStorage).filter(k => k === 'did' || k.startsWith('did_')).length"), 0);
  assert.equal(await evalJS("document.querySelector('#analytics-consent-toggle').disabled"), true, "sin botón Aceptar activo");
  assert.deepEqual(cdn(), []);
  await c.send("Page.removeScriptToEvaluateOnNewDocument", { identifier });
  await c.send("Network.setExtraHTTPHeaders", { headers: {} });
  console.log("ok 6 - GPC con aceptación previa: limpia did/did_*, sin aviso ni tráfico");

  // 7. Páginas de ayuda y confirmaciones: jamás carga ni muestra aviso incluso tras aceptar.
  await evalJS("localStorage.setItem('shareon_analytics_consent', 'accept')");
  for (const p of ["/ayuda", "/en/help", "/ayuda/enviada", "/en/help/sent"]) {
    reset();
    await goto(BASE + p);
    assert.equal(await evalJS("!!document.querySelector('#analytics-consent, #analytics-consent-toggle')"), false, p);
    assert.equal(await evalJS("document.querySelectorAll('script[src*=\"databuddy\"], script[src*=\"analytics-consent.js\"]').length"), 0, p);
    assert.deepEqual(cdn(), [], `sin tráfico en ${p}`);
    const pageCsp = [...headers.values()].map((h) => h["content-security-policy"] ?? h["Content-Security-Policy"]).find(Boolean);
    assert.ok(pageCsp && !pageCsp.includes("databuddy"), `CSP sin DataBuddy en ${p}: ${pageCsp}`);
    if (p === "/ayuda" || p === "/en/help") assert.ok(pageCsp.includes("script-src https://challenges.cloudflare.com;"), p);
    else assert.ok(pageCsp.includes("script-src 'none';"), p);
  }
  assert.deepEqual(cspErrors, [], "sin violaciones de CSP en todo el recorrido");
  console.log("ok 7 - /ayuda, /en/help y confirmaciones: sin aviso ni analítica, CSP exacta");

  // 8. Retirar justo tras aceptar con la red ralentizada: sin did ni eventos, etiqueta eliminada.
  await evalJS("localStorage.removeItem('shareon_analytics_consent'); localStorage.removeItem('databuddy_opt_out'); localStorage.removeItem('databuddy_disabled');");
  await goto(BASE + "/");
  await c.send("Network.setExtraHTTPHeaders", { headers: {} });
  await c.send("Network.emulateNetworkConditions", { offline: false, latency: 8000, downloadThroughput: 1, uploadThroughput: 1 });
  reset();
  await evalJS("[...document.querySelectorAll('#analytics-consent-actions button')].find(b => b.textContent === 'Aceptar').click()");
  assert.equal(await evalJS(`document.querySelectorAll('script[src="${SCRIPT_URL}"]').length`), 1, "etiqueta insertada");
  await evalJS("document.querySelector('#analytics-consent-toggle').click()");
  assert.equal(await evalJS(`document.querySelectorAll('script[src="${SCRIPT_URL}"]').length`), 0, "etiqueta eliminada antes de cargar");
  assert.equal(await evalJS("localStorage.getItem('did')"), null);
  assert.equal(await evalJS("localStorage.getItem('databuddy_opt_out')"), "true");
  assert.equal(await evalJS("localStorage.getItem('databuddy_disabled')"), "true");
  await sleep(1200);
  assert.equal(await evalJS("localStorage.getItem('did')"), null, "la carga en vuelo no crea did");
  const analyticsEvents = requests.filter((r) => r.url.includes("basket.databuddy.cc") && !/\/(opt-out|opt-in)\b/.test(r.url));
  assert.equal(analyticsEvents.length, 0, `sin eventos de analítica: ${JSON.stringify(analyticsEvents.map((r) => r.url))}`);
  await c.send("Network.emulateNetworkConditions", { offline: false, latency: 0, downloadThroughput: -1, uploadThroughput: -1 });
  await evalJS("document.querySelector('#analytics-consent-toggle').click()");
  await evalJS("[...document.querySelectorAll('#analytics-consent-actions button')].find(b => b.textContent === 'Aceptar').click()");
  await waitFor(() => evalJS("!!localStorage.getItem('did')"), "did al reaceptar tras red lenta");
  assert.equal(await evalJS("localStorage.getItem('databuddy_opt_out')"), null);
  assert.equal(await evalJS("localStorage.getItem('databuddy_disabled')"), null);
  assert.notEqual(await evalJS("window.databuddyOptedOut === true"), true, "sin exclusión activa en window");
  assert.notEqual(await evalJS("window.databuddyDisabled === true"), true, "sin desactivación en window");
  console.log("ok 8 - retirar con red lenta: etiqueta eliminada, sin did ni eventos; reaceptar reactiva");

  // 9. Carga normal con accept y marcas de exclusión: no limpia marcas sin «Aceptar» explícito.
  await sleep(1500);
  await evalJS("localStorage.setItem('shareon_analytics_consent', 'accept'); localStorage.setItem('databuddy_opt_out', 'true'); localStorage.setItem('databuddy_disabled', 'true');");
  reset();
  await goto(BASE + "/?marks=1");
  assert.equal(await evalJS(`document.querySelectorAll('script[src*="databuddy"]').length`), 0, "no inyecta");
  assert.equal(await evalJS("localStorage.getItem('databuddy_opt_out')"), "true");
  assert.equal(await evalJS("localStorage.getItem('databuddy_disabled')"), "true");
  assert.equal(requests.filter((r) => r.url === SCRIPT_URL).length, 0, "no carga el script");
  assert.equal(requests.filter((r) => r.url.includes("basket.databuddy.cc") && !/\/(opt-out|opt-in)\b/.test(r.url)).length, 0, "sin eventos de analítica");
  await evalJS("document.querySelector('#analytics-consent-toggle').click()");
  await evalJS("[...document.querySelectorAll('#analytics-consent-actions button')].find(b => b.textContent === 'Aceptar').click()");
  await waitFor(() => evalJS("!!localStorage.getItem('did')"), "did tras aceptar explícitamente");
  assert.equal(await evalJS("localStorage.getItem('databuddy_opt_out')"), null);
  assert.equal(await evalJS("localStorage.getItem('databuddy_disabled')"), null);
  console.log("ok 9 - marcas de exclusión previas: solo «Aceptar» explícito las borra y carga");

  assert.deepEqual(cspErrors, [], "sin violaciones de CSP en todo el recorrido");
  console.log("OK: prueba en navegador real superada");
} catch (err) {
  console.error("FALLO:", err.message);
  process.exitCode = 1;
} finally {
  try { ws?.close(); } catch {}
  if (chrome && chrome.exitCode === null) {
    chrome.kill("SIGKILL");
    await Promise.race([
      new Promise((r) => chrome.once("exit", r)),
      sleep(2000),
    ]);
  }
  try { rmSync(profile, { recursive: true, force: true }); } catch {}
}
