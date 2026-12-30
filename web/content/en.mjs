// English content. Mirrors content/es.mjs; keep both in step. Every claim comes from
// the repository (README.md, CHANGELOG.md, SECURITY.md, whatsnew/) or the app code.
import { PACKAGE, PLAY_URL, VERSION, MIN_ANDROID, LAST_REVIEWED, ANALYTICS_ENABLED } from "../site.config.mjs";
import { table } from "./helpers.mjs";
import { controllerSpan } from "./controller.mjs";

// “This website” in Privacy, depending on ANALYTICS_ENABLED (site.config.mjs).
const websiteAnalytics = ANALYTICS_ENABLED
  ? `<p>The Android app still has no analytics, advertising or crash-reporting SDK; the following applies only to this website, served by Cloudflare Workers.</p>
<p>DataBuddy visit analytics (Free plan) is <strong>disabled by default</strong>: there is no DataBuddy tag in the HTML and the script is loaded only after you choose «Accept» in the consent notice. The legal basis for processing is your <strong>consent</strong> (Art. 6.1.a GDPR); you can withdraw it at any time with the permanent «Withdraw analytics consent» button present on every page except the help form and its confirmation pages, where neither the notice nor analytics is loaded or shown. If Global Privacy Control (GPC) is active in your browser, the script is never loaded.</p>
<p>To remember your choice, we store the key <code>shareon_analytics_consent</code> in <code>localStorage</code> with the value <code>accept</code> or <code>reject</code>; if you accept, the DataBuddy script additionally stores a random visitor ID in <code>localStorage</code> (key <code>did</code>) and a session ID in <code>sessionStorage</code> (key <code>did_session</code>). When you reject or withdraw consent, in addition to <code>shareon_analytics_consent</code>, the browser keeps the marks <code>databuddy_opt_out="true"</code> and <code>databuddy_disabled="true"</code> to stop measurement in other tabs too, and <code>did</code> and the <code>did_*</code> keys are cleared from <code>localStorage</code> and <code>sessionStorage</code>. At ingestion, a hash with a daily rotating salt is applied to the visitor identifier, not to the session identifier. Without accepting, or with GPC, no <code>did</code> is created and no requests are made to <code>cdn.databuddy.cc</code> or <code>basket.databuddy.cc</code>.</p>
<p>After acceptance, the script loads from <code>https://cdn.databuddy.cc/databuddy.2026-12-21.1.js</code> (pinned version with an SRI hash) and sends events to <code>https://basket.databuddy.cc</code>: page, title, referrer, language, timezone, viewport size, time on page and scrolling, outgoing links (including link text), Web Vitals, and <code>utm_*</code> attribution parameters, which are sent as properties. <code>data-strip-params</code> removes only the eight ad-click identifiers <code>gclid</code>, <code>gbraid</code>, <code>wbraid</code>, <code>fbclid</code>, <code>msclkid</code>, <code>ttclid</code>, <code>twclid</code> and <code>li_fat_id</code>; <code>data-track-interactions="false"</code> turns off rage and dead clicks and abandoned forms. The IP address is used for request delivery, security checks and an approximate location (country, region and city), and is not stored in standard analytics event records.</p>
<p>DataBuddy acts as a processor and keeps most data indefinitely while the account is active; there are providers outside the EU, including Axiom in the United States for request logs and Cloudflare and Bunny.net on a global network (details in DataBuddy's <a href="https://www.databuddy.cc/data-policy">data policy</a> and <a href="https://www.databuddy.cc/privacy">privacy policy</a>). When you withdraw consent with the permanent button, the loader invokes DataBuddy's opt-out, clears the local identifier and stops measuring, but sends a final opt-out notification with the identifier to DataBuddy and does not delete data already collected on its servers. To exercise your rights or request deletion of that data, use the <a href="/en/help">help form</a>.</p>
<p>In addition, Cloudflare Turnstile is loaded only on the <a href="/en/help">help form</a> page for spam protection (see below). There are no other third-party scripts or fonts.</p>`
  : `<p>This website uses no cookies of its own, analytics or third-party fonts. It is served by Cloudflare Workers. The only third-party script is Cloudflare Turnstile, and only on the <a href="/en/help">help form</a> page (see below).</p>`;

export const ui = {
  lang: "en",
  locale: "en_US",
  skip: "Skip to content",
  navLabel: "Main",
  langSwitch: "Español",
  home: "Home",
  stepId: "step",
  crumbsLabel: "Breadcrumb",
  footerStatus: `Shareon ${VERSION} is in Production on Google Play. Package <code>${PACKAGE}</code>.`,
  footerContact: `A question or a problem? Use the <a href="/en/help">help form</a>.`,
  footerReviewed: `Content checked against the repository on ${LAST_REVIEWED}.`,
  footerNav: "Footer",
  imgLogoAlt: "",
};

export const pages = [
  {
    id: "home",
    path: "/en/",
    updated: "2026-12-29",
    nav: "Home",
    title: "Shareon: SMB 3, SFTP, FTPS, WebDAV and S3 files on Android, managed by MDM",
    description:
      "Shareon is an Android app to browse and sync files over SMB 3, SFTP, FTPS, FTP, WebDAV and S3. IT configures it with Android Enterprise. On Google Play.",
    hero: true,
    h1: "Your SMB 3, SFTP, FTPS, FTP, WebDAV and S3 files in one Android app",
    intro: `<p class="lead">Shareon is a remote file client for Android. People add their own connections, or the IT team pushes and locks them from its MDM with Android Enterprise managed configuration.</p>
<p><span class="badge">On Google Play</span> Version ${VERSION} is released to Production on Google Play.</p>
<div class="cta-row"><a class="btn" href="${PLAY_URL}">View on Google Play</a><a class="btn btn-alt" href="/en/for-it">For IT: managed configuration</a></div>`,
    body: `
<h2>What is Shareon</h2>
<p>Shareon (version ${VERSION}, package <code>${PACKAGE}</code>) is an Android application to open, manage and sync remote files over SMB 3, SFTP, FTPS, FTP, WebDAV and S3. It runs on Android ${MIN_ANDROID} (API 26) or later, with a Spanish and English interface, and is released to Production on Google Play. The app connects directly from the device to the configured server (or to an external provider, if your organisation sets one up through its MDM), with no intermediary servers of its own and no analytics, advertising or crash-reporting SDK.</p>

<h2>What it does</h2>
<div class="grid">
  <div class="card"><h3>Six protocols</h3><p>SMB 3 (Azure Files, NAS, Windows) encrypted by default, SFTP with password or key and SHA-256 host pinning, explicit FTPS, FTP, WebDAV (Nextcloud, ownCloud, Synology…) and S3 (AWS, MinIO, Wasabi, Backblaze B2, Cloudflare R2). <a href="/en/protocols">Details per protocol</a>.</p></div>
  <div class="card"><h3>Browse and work</h3><p>Sort, search, filter by file type, favourites, upload files or photos, create folders, rename and delete. Starting in version 1.4.0, it adds multi-select to download or delete several files at once, image, text and PDF previews, and offline files.</p></div>
  <div class="card"><h3>Folder sync</h3><p>Copies new or changed files between a device folder and the remote server. Periodic sync is scheduled every 6 hours with WorkManager on unmetered networks, normally Wi-Fi, does not propagate deletions, and flags files modified on both sides as conflicts. <a href="/en/sync-android-nas-smb">Guide to syncing with a NAS</a>.</p></div>
  <div class="card"><h3>Manageable by IT</h3><p>IT teams can push connections, allowed protocols, pinned SSH fingerprints, mandatory encryption, DLP controls and audit events to their SIEM (JSON, CEF or Splunk HEC) through <a href="/en/for-it">Android Enterprise managed configuration</a>.</p></div>
</div>

<h2>Key facts</h2>
${table(
  ["Feature", "Detail"],
  [
    ["Version and availability", `Shareon ${VERSION} (package <code>${PACKAGE}</code>), released to Production on Google Play. Free to download.`],
    ["Requirements", `Android ${MIN_ANDROID} (API 26) or later. Spanish and English interface.`],
    ["Published protocols", "SMB 3, SFTP, FTPS (AUTH TLS), FTP, WebDAV (HTTPS/HTTP) and S3-compatible storage."],
    ["Folder sync", "Optional automatic sync, scheduled every 6 hours on unmetered networks (normally Wi-Fi); preserves local edits on conflict and does not propagate deletions."],
    ["On-device security", "Secrets encrypted with AES-256-GCM and Android Keystore, <code>allowBackup=false</code>, and optional biometric or PIN lock."],
    ["IT management", "39 optional keys in <code>app_restrictions.xml</code> (35 for protocols and MDM policies, 4 for external providers), EMM keyed app states, and optional SIEM audit."],
    ["App privacy", "No user accounts of its own, no own intermediary servers carrying files, and no analytics or advertising SDK."],
  ],
  "Shareon key facts",
)}

<figure class="figure">
  <picture>
    <source type="image/webp" srcset="{{img:social-preview-640.webp}} 640w, {{img:social-preview-1280.webp}} 1280w" sizes="(min-width: 1040px) 1000px, 100vw">
    <img src="{{img:social-preview-1280.webp}}" width="1280" height="640" loading="lazy" decoding="async" alt="Shareon: one Android file client for SMB 3, SFTP, FTPS, WebDAV and S3, manageable from your MDM. Tags: folder sync, Azure Files, Android Enterprise.">
  </picture>
  <figcaption>Project social preview.</figcaption>
</figure>

<h2>Screens</h2>
<p>Connections (highlighting each connection's folder) · Browser with the ⋮ menu on files and folders and multi-select · Image, text and PDF preview · Password · Connection editor with “Test connection” · Step-by-step diagnostics (DNS, TCP, negotiation, authentication, share and listing) · Biometric or PIN lock · Offline files.</p>
<p>The interface is in Spanish and English. Requires Android ${MIN_ANDROID} or later.</p>

<h2>What it does not do yet</h2>
<p>Shareon states its technical and rollout limits plainly. Version ${VERSION} is covered by automated tests and Android emulator flows, although managed configuration delivery from a real EMM console (such as Intune) has not been tested in production yet. Known limitations include:</p>
<ul>
  <li>SMB with NTLMv2 only: no Kerberos or AD DS.</li>
  <li>Sync does not propagate deletions and leaves files changed on both sides untouched, flagging them as conflicts.</li>
  <li>FTPS in explicit mode only (AUTH TLS). Servers that require TLS session reuse on the data channel may fail.</li>
  <li>S3 with Signature V4 and path-style addressing, without temporary credentials (STS).</li>
  <li>No Cryptomator vaults and no remote configuration URL.</li>
</ul>
<p>Many mobile carriers block SMB port 445; the app detects and explains it.</p>

<h2>Frequently asked questions</h2>
{{faq}}

<h2>Install Shareon</h2>
<p>Version ${VERSION} is available on the public Google Play listing for Android ${MIN_ANDROID} or later. For questions or issues, use the <a href="/en/help">help form</a>.</p>
<div class="cta-row"><a class="btn" href="${PLAY_URL}">View on Google Play</a></div>

<h2 id="help">Help</h2>
<p>Do you have a question or a problem with the app? Write to us from the <a href="/en/help">help form</a>. To report a vulnerability, read <a href="/en/security#report">Security</a> first.</p>
`,
    faq: [
      {
        q: "Is Shareon on Google Play?",
        a: `Yes. Shareon ${VERSION} (package ${PACKAGE}) is released to Production on Google Play for devices running Android ${MIN_ANDROID} (API 26) or later, with a Spanish and English interface.`,
      },
      {
        q: "Do I need an MDM to use it?",
        a: "No. Shareon works without an MDM on any compatible Android phone or tablet: each person adds and manages their own SMB 3, SFTP, FTPS, FTP, WebDAV or S3 connections from the main screen. Android Enterprise managed configuration is optional and applies only when deployed through an EMM console.",
      },
      {
        q: "Do my files go through Shareon servers?",
        a: "No. According to the published code, Shareon has no user accounts or intermediary servers of its own: files travel directly between the Android device and the servers you configure (SMB 3, SFTP, FTPS, FTP, WebDAV or S3). If your organisation sets up access to an external provider through its MDM and you sign in to it, the files of that connection go to that provider. Audit events go only to your SIEM if your organisation enables audit_endpoint. The Android app includes no analytics, advertising or crash-reporting SDK.",
      },
      {
        q: "Which Android versions are supported?",
        a: `Shareon supports Android ${MIN_ANDROID} (API 26) or later. Passwords and private keys are protected with Android Keystore and AES-256-GCM, and periodic folder sync requires an unmetered network, normally Wi-Fi.`,
      },
    ],
  },

  {
    id: "nas",
    path: "/en/sync-android-nas-smb",
    updated: "2026-12-29",
    nav: "NAS guide",
    title: "How to sync an Android folder with a NAS over SMB | Shareon",
    description:
      "Learn how to sync an Android folder with your NAS over SMB in Shareon. Choose which way to copy files and troubleshoot connection problems.",
    h1: "How to sync an Android folder with a NAS over SMB",
    // App labels: SyncScreens.kt, EditorScreen.kt, ConnectionsScreen.kt, BrowserScreen.kt and
    // SmbErrors.kt in 1.4.0. Behaviour: Sync.kt, SyncJobs.kt, SafTree.kt and SmbSession.kt.
    intro: `<p>To sync an Android folder with a NAS over SMB, connect your phone to the NAS network over Wi-Fi. In Shareon, add an SMB connection using the NAS address and the shared folder name. Open the folder you want to sync and tap ⋮ → “Sync this folder”. Choose the sync direction and a folder on your phone. You can also enable automatic sync, normally over Wi-Fi.</p>`,
    body: `
<nav class="toc" aria-label="On this page"><ul>
  <li><a href="#requirements">What you need</a></li>
  <li><a href="#steps">Steps</a></li>
  <li><a href="#direction">Which direction to choose</a></li>
  <li><a href="#afterwards">Repeat, check or remove the sync</a></li>
  <li><a href="#limits">Limits worth knowing</a></li>
  <li><a href="#wont-connect">If it won't connect</a></li>
</ul></nav>

<h2 id="requirements">What you need</h2>
<ul>
  <li>A phone or tablet with Android ${MIN_ANDROID} or later and <a href="${PLAY_URL}">Shareon, free on Google Play</a>. This guide covers version ${VERSION}.</li>
  <li>A NAS with SMB turned on and a shared folder. Shareon uses encrypted SMB 3; if you turn encryption off, it also accepts SMB 2. It does not support SMB 1.</li>
  <li>Your NAS user name and password. To copy from the phone to the NAS, that user needs write permission on the folder.</li>
  <li>The phone and the NAS on the same network.</li>
</ul>

<h2 id="steps">Steps</h2>
{{howto}}

<h2 id="direction">Which direction to choose</h2>
${table(
  ["Option in the app", "What it does", "When to use it"],
  [
    ["“Server → device”", "Copies new or changed files on the NAS to the phone.", "Carrying documents or music from the NAS on your phone."],
    ["“Device → server”", "Copies new or changed files on the phone to the NAS.", "Saving your phone's photos to the NAS."],
    ["“Both ways”", "Copies new or changed files on each side to the other.", "Working on the same files in both places."],
  ],
  "Sync directions",
)}
<p>Sync pairs the folder you have open on the NAS with the folder you choose on the phone, including subfolders: the contents of one are copied straight into the other, in the direction you choose. To keep them apart from other files, use a dedicated folder on the side that receives the copy (on both sides with “Both ways”).</p>
<p>If the connection has “Read-only” turned on, only “Server → device” is offered.</p>

<h2 id="afterwards">Repeat, check or remove the sync</h2>
<p>On the “Connections” screen, open the ⋮ menu at the top and go to “Syncs”. Each folder shows the date and result of its last run. The first button, “Sync now”, runs it again; the bin button removes the sync but does not delete the copied files.</p>

<h2 id="limits">Limits worth knowing</h2>
<ul>
  <li><strong>It is not instant.</strong> If you enable repeat sync, Shareon schedules a sync every 6 hours. Android may delay it. That automatic sync requires an unmetered network and a battery that is not low; “Sync now” does not. If the NAS is out of reach at that moment, for example because you are on another Wi-Fi network, that run fails and the next one tries again.</li>
  <li><strong>Sync does not propagate deletions.</strong> A file deleted on one side stays on the other. With “Both ways” it comes back wherever you deleted it; with a one-way sync, it comes back if you delete it at the destination.</li>
  <li><strong>It does not keep older versions.</strong> If you change a file at the source, the new copy replaces the previous one. Do not rely on it as your only backup.</li>
  <li><strong>You resolve conflicts.</strong> If a file has changed on both sides, Shareon leaves both copies alone and lists it in the summary. Save both copies outside the synced folders before choosing which version to keep. Check the sync direction before syncing again. The conflict keeps appearing until you remove the copy you discard from its synced folder.</li>
  <li><strong>An interrupted copy may be left incomplete on the NAS.</strong> It may show up as a conflict next time. Check that the original on the phone is fine, delete the incomplete copy on the NAS and sync again.</li>
  <li><strong>Some names are skipped without a warning.</strong> Files and folders are not copied if their name contains <code>\\ / : * ? " &lt; &gt; |</code> or starts or ends with a space.</li>
</ul>

<h2 id="wont-connect">If it won't connect</h2>
<p>Tap “Test connection” in the connection editor or in the connection's ⋮ menu. The test runs in this order and stops at the first failure: DNS, TCP, SMB negotiation, authentication, shared folder and folder listing. Find the message you see below.</p>
${table(
  ["Message in the app", "What to check"],
  [
    ["“No servers found”", "This only affects the automatic search: the NAS may not announce itself on the network. Check that the phone is on the same Wi-Fi network, or type the NAS IP address in “Server”."],
    ["“Server not found”", "Check the name you typed. If it still fails, use the NAS IP address."],
    ["“Can't connect to that server port”", "Check that the NAS is on, that SMB is enabled and that its IP address has not changed. The usual port is 445. Mobile carriers often block it: use the NAS's Wi-Fi network or a VPN."],
    ["“Incorrect user name or password”", "Enter your NAS user, not one from another account. “Domain” can stay empty if your NAS doesn't use one. Shareon signs in with NTLMv2, not Kerberos."],
    ["“The shared folder or base path doesn't exist”", "“Shared folder (share)” takes the name of the share exactly as the NAS shows it. Subfolders go in “Start subfolder (optional)”."],
    ["“You don't have permission for this folder or action”", "Give that user access to the folder on the NAS, including write access if you want to upload files."],
    ["“The server doesn't support SMB3 encryption”", "Turn on SMB 3 encryption on the NAS if it allows it. If not, and only on a trusted network, edit the connection and turn off “Require SMB3 encryption (mandatory for Azure Files)”: files will travel unencrypted over that network."],
  ],
  "Connection error messages and what to check",
)}
<p>Still not working? Write to us from the <a href="/en/help">help form</a> with the step that fails, without passwords or server names. More technical detail in <a href="/en/protocols#smb">SMB 3 in Shareon</a> and <a href="/en/security#network">Network security</a>.</p>
`,
    // Single source for the visible steps ({{howto}}) and the JSON-LD HowTo.
    howto: [
      { name: "Connect the phone to the NAS's network", text: "Connect your phone over Wi-Fi to the same local network as your NAS." },
      { name: "Create an SMB connection", text: "Open Shareon, tap “Add connection” and check that it says “Protocol: SMB”. Tap “Find servers on my network” and pick your NAS. If it isn't listed, type its name or IP address in “Server”." },
      { name: "Enter the folder and user", text: "Type the folder name in “Shared folder (share)” and fill in “User name” and “Password” with your NAS details. Leave SMB3 encryption on." },
      { name: "Test and save", text: "Tap “Test connection”. When you see “All good.”, tap “Save”." },
      { name: "Open the NAS folder", text: "Tap the connection and go to the folder you want to sync. Tap the ⋮ menu at the top and choose “Sync this folder”." },
      { name: "Choose the direction", text: "Select “Server → device”, “Device → server” or “Both ways”. To have it repeat on its own, also tick “Repeat every 6 hours on Wi-Fi”." },
      { name: "Choose the folder on the phone", text: "Tap “Choose device folder”, select the folder and grant access. The first copy starts right away: keep the app open until “Sync finished” appears, then check the summary." },
    ],
  },

  {
    id: "it",
    path: "/en/for-it",
    updated: "2026-12-29",
    nav: "For IT",
    title: "Shareon for IT: Android Enterprise managed configuration",
    description:
      "Shareon's managed configuration keys: connections, allowed protocols, SSH fingerprints, DLP, audit to your SIEM and status in the MDM console.",
    h1: "Shareon for IT: managed configuration",
    intro: `<p>Shareon supports Android Enterprise managed configurations. With a compatible MDM, IT teams can define connections, limit protocols, restrict file uploads, deletion and export, and configure event forwarding to their SIEM. Delivery from a real EMM console has not been tested yet.</p>
<p>The schema ships with the app, so a compatible EMM console shows every key with its title and description.</p>`,
    body: `
<div class="note" role="note">
  <p><strong>Managed configuration in the Google Play version.</strong> Shareon ${VERSION}, released to Production, includes the managed configuration schema and applies the values that Android delivers to it from the MDM.</p>
  <p>No real deployment on Intune or another EMM, work profile or managed physical device has been tested yet. What follows describes the implemented behaviour, covered by automated tests.</p>
</div>

<nav class="toc" aria-label="On this page"><ul>
  <li><a href="#keys">Keys at a glance</a></li>
  <li><a href="#connections">Several connections (connections_json)</a></li>
  <li><a href="#policies">Policies and DLP</a></li>
  <li><a href="#audit">Audit to your SIEM</a></li>
  <li><a href="#status">Status in the MDM console and diagnostics</a></li>
  <li><a href="#retire">Retiring a connection</a></li>
  <li><a href="#faq">Frequently asked questions</a></li>
</ul></nav>

<h2 id="keys">Keys at a glance</h2>
<p>The app declares 39 keys in <code>app_restrictions.xml</code> (all optional). The 35 that apply to the published protocols and MDM management are summarised here.</p>
<p>The other 4 let a company set up its own OAuth apps for external providers. If you send them and the policy allows those connections, the user can sign in to that provider: the app stores the tokens encrypted on the device, and the files of that connection go to the provider, not to a server of yours. This integration has only been tested against simulations, not with real accounts. More in <a href="/en/privacy">Privacy</a>.</p>
${table(
  ["Group", "Keys", "Default"],
  [
    ["Connection 1", "<code>smb_display_name</code>, <code>protocol</code>, <code>smb_host</code>, <code>smb_share</code>, <code>smb_path</code>, <code>smb_domain</code>, <code>smb_username</code>, <code>smb_password</code>, <code>smb_port</code>", "<code>protocol</code> = <code>smb</code>; <code>smb_port</code> = 445"],
    ["Connection 1: SMB", "<code>smb_encrypt</code>, <code>smb_read_only</code>", "true, false"],
    ["Connection 1: SFTP", "<code>host_key</code> (<code>SHA256:…</code> fingerprint), <code>ssh_private_key</code> (OpenSSH/PEM)", "—"],
    ["Several connections", "<code>connections_json</code>", "—"],
    ["Locking and operations", "<code>lock_connections</code>, <code>allow_user_connections</code>, <code>allow_upload</code>, <code>allow_create_folder</code>, <code>allow_rename</code>, <code>allow_delete</code>, <code>allow_export</code>, <code>require_app_lock</code>", "true (except <code>require_app_lock</code> = false)"],
    ["Protocols and encryption", "<code>allowed_protocols</code>, <code>allow_insecure_connections</code>, <code>require_sftp_host_key</code>", "all, true, false"],
    ["Audit", "<code>audit_endpoint</code>, <code>audit_format</code>, <code>audit_token</code>, <code>audit_include_paths</code>", "empty (no audit), <code>json</code>, —, true"],
    ["Identity (variables)", "<code>user_name</code>, <code>user_email</code>, <code>device_name</code>, <code>device_serial</code>", "Fill <code>%USER_NAME%</code>, <code>%EMAIL%</code>, <code>%DEVICE_NAME%</code>, <code>%SERIAL%</code>"],
    ["Other", "<code>config_version</code>, <code>support_message</code>", "—"],
  ],
  "Managed configuration keys by group",
)}
<ul>
  <li><code>protocol</code> accepts <code>smb</code>, <code>sftp</code>, <code>ftps</code>, <code>ftp</code>, <code>webdavs</code>, <code>webdav</code> and <code>s3</code>.</li>
  <li><code>smb_host</code> accepts a URL such as <code>smb://account.file.core.windows.net/share1/docs</code>.</li>
  <li>Booleans are also accepted as text (<code>"true"</code>, <code>"false"</code>, <code>"1"</code>, <code>"sí"</code>). An unrecognised value falls back to its safe default and raises a <code>config_warnings</code> entry naming the key and the value applied, never the value received.</li>
  <li>A password sent by the MDM is visible to its administrators. If left empty, the app asks for it once and stores it encrypted on the device.</li>
</ul>

<h2 id="connections">Several connections (<code>connections_json</code>)</h2>
<p>A JSON list of connections. It also accepts <code>{"connections":[...]}</code> and FE File Explorer's JSON.</p>
<pre tabindex="0"><code>[
  {"id": "azure", "name": "Azure Files", "host": "account.file.core.windows.net",
   "share": "docs", "domain": "AZURE", "username": "account"},
  {"id": "sftp", "name": "SSH server", "protocol": "sftp", "host": "files.example.com",
   "username": "%USER_NAME%", "path": "/home/%USER_NAME%",
   "host_key": "SHA256:&lt;server fingerprint&gt;"},
  {"id": "cloud", "name": "Nextcloud",
   "host": "https://cloud.example.com/remote.php/dav/files/%USER_NAME%",
   "username": "%USER_NAME%"},
  {"id": "s3", "name": "S3 backups", "protocol": "s3", "host": "s3.eu-west-1.amazonaws.com",
   "share": "my-bucket", "region": "eu-west-1", "read_only": true}
]</code></pre>
<ul>
  <li><code>protocol</code> can be omitted when <code>host</code> is a URL (<code>smb://</code>, <code>sftp://</code>, <code>ftps://</code>, <code>ftp://</code>, <code>davs://</code>, <code>https://</code>, <code>http://</code>).</li>
  <li><code>share</code> is the shared folder in SMB (required), the base path in WebDAV, the root folder in SFTP and FTP, and the bucket in S3.</li>
  <li>A <code>private_key</code> travels inside the configuration and MDM administrators can see it. Prefer a dedicated, read-only key on the server.</li>
</ul>

<h2 id="policies">Policies and DLP</h2>
<ul>
  <li><strong>Allowed protocols.</strong> Connections using a protocol not allowed by <code>allowed_protocols</code> or <code>allow_insecure_connections</code> stay listed, blocked and with the reason, and users cannot create them. <code>allow_insecure_connections</code> = false removes FTP, WebDAV over HTTP and unencrypted SMB.</li>
  <li><strong>SFTP fingerprints.</strong> With <code>require_sftp_host_key</code> = true, an SFTP connection needs a valid <code>host_key</code> in <code>SHA256:…</code> format; a key remembered on first use (TOFU) is not enough. MD5 fingerprints are no longer accepted. <a href="/en/security#sftp">How to migrate</a>.</li>
  <li><strong>Operations.</strong> <code>allow_upload</code>, <code>allow_create_folder</code>, <code>allow_rename</code>, <code>allow_delete</code> and <code>allow_export</code> limit what users can do with files.</li>
  <li><strong>Own connections.</strong> <code>allow_user_connections</code> decides whether users can add their own, and <code>lock_connections</code> whether they can edit managed ones.</li>
  <li><strong>App lock.</strong> <code>require_app_lock</code> requires unlocking with biometrics or PIN.</li>
</ul>
<p>The policy is checked again when cached sessions are reused, before and after each operation and while downloads, uploads and syncs report progress. The checks are cooperative: a network call already in progress may wait for its timeout, and bytes already accepted by a server cannot be undone.</p>
<p>With FTPS (verified), each new TLS connection checks the profile’s current CA and is rejected if the CA has been removed; a data connection that is already open may finish, but the file is not published under its final name. With WebDAVS and S3, a transfer already in progress may finish. To cut off an open session immediately, also remove or change the connection in your MDM.</p>
<p><strong>Certificates in the profile.</strong> CAs installed by the user or the MDM are only accepted on managed connections that keep their original protocol, server and port, and never on AWS S3; the audit collector configured by IT also accepts them. To keep trust from depending on certificates that each person adds by hand, prevent manual certificate installation in the profile, distribute CAs only through your EMM console's certificate policy, and review the profile's certificate store before rollout. Android does not tell ShareOn who installed each CA.</p>

<h2 id="audit">Audit to your SIEM</h2>
<p>With <code>audit_endpoint</code> the app records every action and sends it to your SIEM. Without that key it records nothing.</p>
<p>With <code>audit_include_paths=false</code>, ShareOn sends hashes of operation paths in <code>path</code> and <code>target</code> when present. The <code>share</code> field still contains the share or base folder configured for the connection in plain text. With SFTP, FTP, WebDAV and external providers, that folder can be a path. For example, if the base is <code>/equipos/persona-017</code>, the collector can read that value even when operation paths are hidden. This option does not anonymize the event.</p>
<p>Auditing also covers employee-created connections, which are allowed by default, and company connections employees can edit when <code>lock_connections</code> is off. In both cases, the base folder is sent in plain text and may identify a person. If IT needs to control all base folders, turn off <code>allow_user_connections</code> and keep <code>lock_connections</code> on before enabling auditing.</p>
<p>Before enabling auditing, review the base folders. Use neutral names and avoid personal names, accounts, individual identifiers and sensitive data. If a base folder may identify someone and must stay out of the collector, keep ShareOn auditing off until you configure a suitable base folder. If events have already been sent, review the records received, access to them and retention with the person responsible for the collector.</p>
${table(
  ["Aspect", "Detail"],
  [
    ["Events", "<code>connect</code>, <code>login_failed</code>, <code>file_open</code>, <code>file_offline</code>, <code>export_share</code>, <code>export_open_with</code>, <code>export_save</code>, <code>file_upload</code>, <code>folder_create</code>, <code>file_rename</code>, <code>file_delete</code>, <code>folder_sync</code>, <code>config_applied</code>. Each with <code>outcome</code> = <code>success</code>, <code>failure</code> or <code>blocked</code> (blocked by policy)."],
    ["Content", "User, email, device and serial number (from the identity variables), connection, protocol, server, share, path, size and error."],
    ["Destinations", "<code>https://…</code> by POST (<code>json</code>, <code>cef</code> or <code>splunk_hec</code>) or <code>tls://host:6514</code> (RFC 5424 syslog over TLS, in CEF or JSON). Plain HTTP and unencrypted syslog are rejected."],
    ["Token", "A bare value is sent as <code>Authorization: Bearer …</code> (<code>Splunk …</code> with HEC). <code>Header: value</code> is also accepted. Diagnostics hides it."],
    ["Delivery", "On-disk queue of up to 5000 events (when full, the oldest are dropped and counted), sent with WorkManager when online, exponential backoff and batches of 200."],
  ],
  "Audit to your SIEM",
)}
<p>Examples: Splunk with <code>https://splunk:8088/services/collector/event</code> and <code>splunk_hec</code>; QRadar, ArcSight or a Sentinel AMA forwarder with <code>tls://collector:6514</code> and <code>cef</code>; Logstash, Cribl or Fluent Bit with <code>https://…</code> and <code>json</code>.</p>

<h2 id="status">Status in the MDM console and diagnostics</h2>
<p>The app reports its status to the EMM console (keyed app states) under <code>config</code>, <code>config_warnings</code> and <code>audit_delivery</code>. An active delivery failure or a recorded loss, such as a queue overflow, is reported as <code>ERROR</code>.</p>
<p>The Diagnostics screen shows the effective policies and the reason for each block, the fingerprint and credential status without their values, and the audit queue with the last delivery and a “Send now” button. It does not show connection names, URLs, paths, user names or the collector endpoint, and it never sends a report on its own.</p>
<p>The app rereads its configuration on start and when it returns to the foreground, and listens for <code>ACTION_APPLICATION_RESTRICTIONS_CHANGED</code>. If reading the configuration fails, it keeps the last applied policy.</p>

<h2 id="retire">Retiring a connection</h2>
<p>Send the connection with <code>status: delete</code>. The app deletes its password, private key, OAuth tokens, sync jobs and state, local settings and offline files. It does not delete the shared device folder or user files outside its caches. Diagnostics shows pending clean-up; wait until it reaches zero before reusing the same ID.</p>

<h2 id="faq">Frequently asked questions</h2>
{{faq}}
`,
    faq: [
      {
        q: "Does it work with my MDM?",
        a: "Shareon declares its managed configuration schema like any Android Enterprise app, so a compatible EMM console shows its keys. It has not been tested in a real Intune or other EMM deployment yet: start with a few devices.",
      },
      {
        q: "Does the Google Play version support managed configuration?",
        a: `Yes. Shareon ${VERSION} includes the schema and reads Android Enterprise managed configuration. Delivery from a real EMM console has not been tested yet.`,
      },
      {
        q: "What happens to a connection that breaks the policy?",
        a: "It stays listed, blocked and with the reason, and a warning appears in Diagnostics. A saved local edit with the same ID does not replace it.",
      },
      {
        q: "Do I need audit to use the app?",
        a: "No. Without audit_endpoint the app does not record or send any event.",
      },
    ],
  },

  {
    id: "security",
    path: "/en/security",
    updated: "2026-12-18",
    nav: "Security",
    title: "Shareon security: encryption, SSH fingerprints, DLP and reporting",
    description:
      "How Shareon protects credentials and connections: Android Keystore, encrypted SMB 3, SHA-256 SFTP fingerprints, DLP controls and how to report a vulnerability.",
    h1: "Security",
    intro: `<p>What Shareon protects on the device and on the network, which controls IT has, and how to report a vulnerability.</p>`,
    body: `
<nav class="toc" aria-label="On this page"><ul>
  <li><a href="#report">Report a vulnerability</a></li>
  <li><a href="#device">On the device</a></li>
  <li><a href="#network">On the network</a></li>
  <li><a href="#sftp">SFTP fingerprints</a></li>
  <li><a href="#dlp">Controls for IT (DLP)</a></li>
  <li><a href="#development">In development</a></li>
</ul></nav>

<h2 id="report">Report a vulnerability</h2>
<p>Do not post the details publicly. Write to us through the <a href="/en/help">help form</a> (topic “Other question”, with the message starting with “Security”) and include the app version, the Android version, the protocol and server software involved (without real host names or credentials) and the steps to reproduce. We reply as soon as possible. Only the latest version receives fixes.</p>
<p>Also in <a href="/.well-known/security.txt">/.well-known/security.txt</a>.</p>

<h2 id="device">On the device</h2>
<ul>
  <li>Passwords, private keys and tokens are stored encrypted with AES-256-GCM and an Android Keystore key.</li>
  <li>The app disallows backup (<code>allowBackup</code> = false) and excludes its data from cloud backup and device-to-device transfer.</li>
  <li>The optional lock uses the system biometrics or PIN; IT can make it mandatory with <code>require_app_lock</code>.</li>
  <li>Offline copies and previews are stored in the app's private storage.</li>
</ul>

<h2 id="network">On the network</h2>
<ul>
  <li><strong>SMB 3</strong> encrypts data by default (<code>smb_encrypt</code> = true).</li>
  <li id="ca"><strong>FTPS, WebDAV over HTTPS and S3 over HTTPS</strong> validate the certificate with the system CAs. CAs installed by the user or the MDM are only accepted on managed connections that keep their original protocol, server and port, and never on AWS S3. The audit collector configured by IT also accepts them.</li>
  <li><strong>Personal connections with a private CA.</strong> If the server certificate depends on a CA that is not a system CA, the app rejects the connection, even if that CA is installed on the device. To connect, the server needs a certificate issued by a system CA.</li>
  <li><strong>WebDAV with HTTP Digest</strong> prefers a compatible SHA-256 challenge. When MD5 ends up being used, it still works and “Test connection” shows a warning.</li>
  <li><strong>SFTP</strong> uses sshj 0.40, which verifies Ed25519 signatures with BouncyCastle instead of the unmaintained <code>net.i2p.crypto:eddsa</code> library (CVE-2020-36843). Key exchange starts with <code>curve25519-sha256</code>; this sshj version offers no post-quantum hybrid exchange yet.</li>
  <li><strong>FTP and WebDAV over HTTP</strong> are not encrypted. The app warns when you choose them and IT can forbid them with <code>allow_insecure_connections</code> = false.</li>
  <li>With an SFTP private key, the passphrase only decrypts it on the device; it is never reused as the remote password.</li>
</ul>

<h2 id="sftp">SFTP fingerprints</h2>
<p>With <code>host_key</code>, any other server key is rejected before the password is sent. Without it, the first key is remembered and a later change is blocked. With <code>require_sftp_host_key</code> = true, only an explicit, valid fingerprint is accepted.</p>
<p>Only the OpenSSH <code>SHA256:…</code> format is accepted. An MD5 fingerprint (<code>MD5:aa:bb:…</code> or <code>aa:bb:…</code>) is a configuration error: the managed connection is blocked and the app does not connect. To migrate, use the SHA-256 fingerprint of the <em>same</em> host key:</p>
<pre tabindex="0"><code>ssh-keyscan host &gt; keys.txt
ssh-keygen -l -E md5 -f keys.txt      # find the line whose MD5 matches
ssh-keygen -l -E sha256 -f keys.txt   # copy the SHA256:… of that same line</code></pre>
<p>The app checks the fingerprint against the key it negotiates, which is Ed25519 when the server offers one. If you no longer have the old fingerprint, confirm the SHA-256 one through a trusted channel with the server administrator.</p>

<h2 id="dlp">Controls for IT (DLP)</h2>
<ul>
  <li>Allow or forbid uploading, creating folders, renaming, deleting and exporting (share, open with another app, save to the device).</li>
  <li>Allowed protocols and a ban on unencrypted connections.</li>
  <li>Connections locked for the user and a ban on adding their own.</li>
  <li>Audit to your SIEM with the <code>blocked</code> outcome when a policy stops an action, and paths as hashes if preferred.</li>
</ul>
<p>Every key is described in <a href="/en/for-it">For IT</a>.</p>

<h2 id="development">In development</h2>
<ul>
  <li>No signing key, password or OAuth client value is stored in the repository.</li>
  <li>Every pull request goes through secret scanning, static analysis (SAST) and a dependency review.</li>
</ul>
<p class="muted">Testing uses Kotlin/JUnit and Robolectric with local test servers. It does not certify legal compliance or replace an external audit.</p>
`,
  },

  {
    id: "protocols",
    path: "/en/protocols",
    updated: "2026-12-29",
    nav: "Protocols",
    title: "Shareon protocols: SMB 3, SFTP, FTPS, FTP, WebDAV and S3",
    description:
      "What Shareon supports for each protocol: encrypted SMB 3, SFTP with key and fingerprint, explicit FTPS, FTP, WebDAV with Basic and Digest, and S3-compatible storage.",
    h1: "Protocols",
    intro: `<p>Shareon connects over SMB 3, SFTP, FTPS, FTP, WebDAV and S3. SFTP and FTPS always encrypt the connection; SMB and S3 do so by default, WebDAV only over HTTPS, and FTP never. For a NAS or Windows PC on your network, SMB is the usual choice.</p>
<p>What Shareon supports for each protocol, which library it uses and its known limits.</p>`,
    body: `
${table(
  ["Protocol", "Encryption", "Typical use", "<code>protocol</code> value"],
  [
    ['<a href="#smb">SMB 3</a>', "Yes, by default", "Azure Files, NAS, Windows", "<code>smb</code>"],
    ['<a href="#sftp">SFTP</a>', "Yes (SSH)", "Linux and SSH servers", "<code>sftp</code>"],
    ['<a href="#ftps">FTPS</a>', "Yes (explicit TLS)", "FTP servers with TLS", "<code>ftps</code>"],
    ['<a href="#ftp">FTP</a>', "No", "Legacy servers", "<code>ftp</code>"],
    ['<a href="#webdav">WebDAV</a>', "With HTTPS", "Nextcloud, ownCloud, Synology", "<code>webdavs</code> / <code>webdav</code>"],
    ['<a href="#s3">S3</a>', "With HTTPS", "AWS, MinIO, Wasabi, Backblaze B2, Cloudflare R2", "<code>s3</code>"],
  ],
  "Protocols at a glance",
)}

<h2 id="smb">SMB 3</h2>
<ul>
  <li>smbj 0.15 library. SMB 3.1.1, 3.0.2 and 3.0 dialects, with data encryption. If encryption is turned off for the connection, SMB 2.1 and 2.0.2 too.</li>
  <li>NTLMv2 authentication. Kerberos and AD DS are not supported.</li>
  <li>Port 445 by default. Many mobile carriers block it; the app detects and explains it.</li>
  <li>Step-by-step diagnostics: DNS, TCP, negotiation, authentication, share and listing.</li>
  <li>Guide: <a href="/en/sync-android-nas-smb">sync an Android folder with a NAS</a>.</li>
</ul>

<h2 id="sftp">SFTP</h2>
<ul>
  <li>sshj 0.40 library. Password or OpenSSH/PEM private key authentication.</li>
  <li>Server fingerprint pinned in <code>SHA256:…</code> format, or remembered on first connection. <a href="/en/security#sftp">More on fingerprints</a>.</li>
  <li>Key exchange with <code>curve25519-sha256</code> first.</li>
</ul>

<h2 id="ftps">FTPS</h2>
<ul>
  <li>Apache Commons Net 3.11 library. Explicit mode (AUTH TLS).</li>
  <li>Validates the certificate with the system CAs. Those installed by the user or the MDM only work on managed connections with no change of protocol, server or port; a personal connection with a private CA is rejected. <a href="/en/security#ca">More on certificates</a>.</li>
  <li>Known limit: servers that require TLS session reuse on the data channel (vsftpd <code>require_ssl_reuse=YES</code>) may fail.</li>
</ul>

<h2 id="ftp">FTP</h2>
<ul>
  <li>Not encrypted: the app warns when you choose it.</li>
  <li>IT can forbid it with <code>allow_insecure_connections</code> = false or by leaving it out of <code>allowed_protocols</code>.</li>
</ul>

<h2 id="webdav">WebDAV</h2>
<ul>
  <li>OkHttp 4.12 HTTP client. Over HTTPS or HTTP (the latter unencrypted).</li>
  <li>Over HTTPS, private CAs have the same limit as with FTPS. <a href="/en/security#ca">More on certificates</a>.</li>
  <li>Basic and Digest authentication; with Digest it prefers SHA-256 and warns when MD5 is used.</li>
  <li>For servers such as Nextcloud, ownCloud or Synology. For Nextcloud, the address is <code>https://server/remote.php/dav/files/user</code>.</li>
</ul>

<h2 id="s3">S3</h2>
<ul>
  <li>Signature V4 (tested with the official AWS vectors) and path-style addressing.</li>
  <li>User = access key ID, password = secret key, <code>share</code> = bucket (empty to list all), <code>region</code> to match the endpoint.</li>
  <li>If the connection's region is not the bucket's, the app says so and shows the correct one when the server provides it. Edit the connection with the matching server and region.</li>
  <li>Over HTTPS, private CAs have the same limit as with FTPS and are not accepted on AWS S3. <a href="/en/security#ca">More on certificates</a>.</li>
  <li>No temporary credentials (STS). <code>encrypt: false</code> uses HTTP and only makes sense for a local MinIO.</li>
</ul>
`,
  },

  {
    id: "changelog",
    path: "/en/changelog",
    updated: "2026-12-29",
    nav: "Changelog",
    title: "Shareon changelog: what is new in each version",
    description:
      "What changes for users and IT admins in each Shareon version, from the project CHANGELOG.",
    h1: "Changelog",
    intro: `<p>What changes for users and IT admins in each version. Summary of the project CHANGELOG.</p>`,
    body: `
<h2 id="v1-4-0">1.4.0</h2>
<p class="muted">Version in Production on Google Play.</p>
<h3>Added</h3>
<ul>
  <li>Select several files to download or delete them at once: long press a row to mark it, then tap others. Downloads ask for one phone folder and never overwrite a file; deleting asks for one confirmation with the number of files and folders. If something fails or you cancel, a summary says what happened. IT admins: <code>allow_export</code>, <code>allow_delete</code> and read-only connections apply to each file, and each file has its own audit event.</li>
</ul>
<h3>Changed</h3>
<ul>
  <li>Redesigned connection list: each connection highlights its folder.</li>
  <li>The ⋮ menu is now on folders too and replaces long press as the way to open actions for a single file or folder.</li>
</ul>
<h3>Fixed</h3>
<ul>
  <li>In landscape with three-button navigation, the system bar no longer covers each file's menu or the add button inside a folder.</li>
  <li>S3: when the region of a connection is wrong, ShareOn says so and names the correct region if the server gives it, instead of reporting a missing folder or a wrong password. “Test connection” and Diagnostics show the same message, and the app never changes the region by itself.</li>
</ul>

<h2 id="v1-3-1">1.3.1</h2>
<p class="muted">Previous version.</p>
<h3>Fixed</h3>
<ul>
  <li>Opening a folder or going back now shows that folder's list in ShareOn. In 1.3.0 the previous list could stay on screen while taps acted on the new one.</li>
</ul>

<h2 id="v1-3-0">1.3.0</h2>
<p class="muted">Previous version.</p>
<h3>Added</h3>
<ul>
  <li>Open the newly saved document from the download confirmation when export is allowed.</li>
  <li>Filter a folder by file type from the Sort menu.</li>
</ul>
<h3>Fixed</h3>
<ul>
  <li>Sync preserves a local edit when the remote copy has also changed or there is no verified common baseline, and flags it as a conflict.</li>
  <li>FTP and FTPS transfers report an incomplete result instead of showing success.</li>
  <li>IT admins: a managed connection rejected by the policy (<code>allowed_protocols</code>, <code>require_sftp_host_key</code> without a valid fingerprint, or <code>allow_insecure_connections</code> false with an unencrypted protocol) now stays listed but blocked, with the policy's reason. A saved local edit with the same ID no longer takes its place, and its sync jobs stop with that reason.</li>
  <li>IT admins: temporary failures reading managed settings preserve the last applied policy and SIEM configuration.</li>
</ul>
<h3>Changed</h3>
<ul><li>IT admins: SFTP <code>host_key</code> only accepts OpenSSH <code>SHA256:…</code> fingerprints. <strong>Installations that pin with MD5 stop connecting until the pin is replaced</strong> with the SHA-256 fingerprint of the same host key. <a href="/en/security#sftp">How to migrate</a>.</li></ul>
<h3>Security</h3>
<ul>
  <li>WebDAV with HTTP Digest prefers a compatible SHA-256 challenge and warns when MD5 is used.</li>
  <li>SFTP keeps <code>curve25519-sha256</code> as the first key exchange; a regression test pins the order.</li>
  <li>SFTP uses sshj 0.40, which verifies Ed25519 signatures with BouncyCastle (CVE-2020-36843).</li>
</ul>

<h2 id="v1-2-0">1.2.0</h2>
<p class="muted">Previous version.</p>
<ul>
  <li>Every file in the list has a visible ⋮ button that opens its actions.</li>
  <li>If an image or PDF cannot be previewed, the app offers to open it in another app instead of loading forever or showing an unrelated warning.</li>
  <li>Improved stability when opening damaged PDFs.</li>
  <li>After “Download to device”, the notice shows the name the file was saved with, when the storage app reports it.</li>
  <li>IT admins: a managed yes/no setting with an unrecognised value still falls back to its safe default, and now also raises a <code>config_warnings</code> error naming the key and the value applied, never the value received.</li>
</ul>

<h2 id="v1-1-0">1.1.0</h2>
<p>Version of the code when the project repository was created on 30 November 2026. Earlier history is not recorded.</p>
`,
  },

  {
    id: "help",
    path: "/en/help",
    updated: "2026-12-18",
    nav: "Help",
    title: "Shareon help: write to the team through the form",
    description:
      "Form to write to the Shareon team: a problem with the app, a question or any other request. We reply to the email address you give us.",
    h1: "Help",
    intro: `<p>Write to us if something does not work in the app or if you have another question. Your message reaches the Shareon team by email and we reply to the address you give.</p>`,
    body: `
<div class="note" role="note">
  <p>Shareon is run by a small team. This form is not a formal support service: we read every message, but we cannot guarantee a response time.</p>
</div>

<h2 id="form">Your message</h2>
{{helpform}}

<h2 id="before">Before you write</h2>
<ul>
  <li>If the app won't connect to your NAS, first try <a href="/en/sync-android-nas-smb#wont-connect">what to check for each error message</a>.</li>
  <li>For a connection problem, include the app version, the Android version and the protocol. The app's Diagnostics screen shows the step that fails.</li>
  <li>Do not include passwords, private keys, tokens or real server names.</li>
  <li>For a vulnerability, choose “Other question”, start the message with “Security” and do not post it publicly. More in <a href="/en/security#report">Security</a>.</li>
</ul>
<p class="muted">What we do with the form data: <a href="/en/privacy#help-form">Privacy</a>.</p>
`,
  },

  {
    id: "privacy",
    path: "/en/privacy",
    // Aviso actualizado (ADR-87: reclamación ante una autoridad de control; analítica DataBuddy Free).
    updated: "2026-12-29",
    nav: "Privacy",
    title: "Shareon privacy: what the app stores and where it connects",
    description:
      "What Shareon stores on your device, which servers it connects to and what your organisation can see if it manages the app with an MDM. No analytics or ads in the app.",
    h1: "Privacy",
    intro: `<p>What Shareon stores, where it connects and what your organisation can see. This page describes what the app's code does as of ${LAST_REVIEWED}.</p>`,
    body: `
<h2>Summary</h2>
<ul>
  <li>Shareon has no user accounts of its own and no servers of its own that your files pass through.</li>
  <li>The app's dependencies include no analytics, advertising or crash-reporting SDK.</li>
  <li>Your connection details stay on the device, with secrets encrypted.</li>
  <li>If your organisation manages the app and turns on audit, it receives a log of your actions.</li>
</ul>

<h2>What the app stores on your device</h2>
<ul>
  <li><strong>Connections</strong>: server, folder, user name and options, plus your favourites and hidden connections.</li>
  <li><strong>Secrets</strong>: passwords, SSH private keys, S3 access keys and, if you sign in to an external provider set up by your organisation, that account's tokens, encrypted with AES-256-GCM and an Android Keystore key.</li>
  <li><strong>Offline files and previews</strong>, in the app's private storage.</li>
  <li><strong>Sync state</strong>: sizes, dates and a fingerprint of each synced folder's configuration (no passwords, keys or tokens).</li>
  <li><strong>SSH fingerprints</strong> remembered for SFTP servers.</li>
  <li><strong>Audit queue</strong>, only if your organisation turns it on (see below).</li>
</ul>
<p>This data is excluded from Android backup and from transfer to another device.</p>

<h2>Where it connects</h2>
<ul>
  <li>To the servers that you or your organisation configure (SMB, SFTP, FTPS, FTP, WebDAV, S3). Files travel directly between the device and that server.</li>
  <li>To an external provider, only if your organisation sets up that access through its MDM and you sign in to it. You do so on the provider's page, so the app does not receive your password: it stores the access tokens on the device. The files of that connection travel between the device and that provider, which handles them under its own terms.</li>
  <li>To your organisation's audit collector (SIEM), only if it sets <code>audit_endpoint</code>.</li>
</ul>

<h2>If your organisation manages the app</h2>
<ul>
  <li>Its MDM can send connections (including passwords or keys, which its administrators can see) and restrictions.</li>
  <li>It can send your name, email, device name and serial number to fill configuration variables.</li>
  <li>With audit on, every action (connect, open, upload, rename, delete, export, sync…) is sent to its SIEM with user, email, device, serial number, connection, server, path (or its hash), size and outcome.</li>
  <li>The app reports the status of its configuration and audit delivery to the MDM console.</li>
</ul>

<h2>Android permissions</h2>
<p>Full list of permissions the app declares (merged manifest of the published build):</p>
<ul>
  <li><strong>Internet</strong> (<code>INTERNET</code>): to connect to your servers and accounts.</li>
  <li><strong>Network state</strong> (<code>ACCESS_NETWORK_STATE</code>): so periodic sync waits for an unmetered network (Wi‑Fi) and audit sending waits for a connection.</li>
  <li><strong>Keep device awake</strong> (<code>WAKE_LOCK</code>): so a background job can finish without the device sleeping halfway through.</li>
  <li><strong>Run at startup</strong> (<code>RECEIVE_BOOT_COMPLETED</code>): to reschedule periodic sync and pending audit sends after the device restarts.</li>
  <li><strong>Biometrics</strong> (<code>USE_BIOMETRIC</code>): for the optional app lock. The system performs the check; the app never receives your fingerprint or face.</li>
  <li><strong>Fingerprint</strong> (<code>USE_FINGERPRINT</code>): the same as above, for older Android versions.</li>
  <li><strong>Internal app permission</strong> (<code>app.shareon.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION</code>): added by the AndroidX library so only the app itself can signal its internal receivers. It gives no access to your data and you are never asked for it.</li>
</ul>
<p>The three network and background permissions are declared by WorkManager, the Android library that runs scheduled sync. The app does not request <code>FOREGROUND_SERVICE</code>: it is explicitly removed from the manifest. It does not ask for contacts, location, camera, microphone, notifications or storage.</p>

<h2>Deleting your data</h2>
<p>Deleting a connection removes its password, private key, tokens, sync state, local settings and offline files. Uninstalling the app removes everything it stores. Files you saved yourself outside the app are not touched.</p>

<h2>This website</h2>
${websiteAnalytics}

<h2 id="help-form">Help form</h2>
<ul>
  <li><strong>What it collects</strong>: your name (optional), the email address where you want the reply, the topic you choose and your message.</li>
  <li><strong>What for</strong>: only to read your request and reply to you. It is not used for advertising or added to any list.</li>
  <li><strong>Where it goes</strong>: this website's server (Cloudflare Workers) sends it by email, through Cloudflare Email Routing, to the Shareon team. The website does not store it in any database. Your email address is set as the reply-to address so we can answer you.</li>
  <li><strong>Spam protection</strong>: sending is protected by Cloudflare Turnstile, which loads a Cloudflare script on that page and analyses browser signals to tell people from automated programs. Cloudflare handles that data under its <a href="https://www.cloudflare.com/turnstile-privacy-policy/">Turnstile privacy notice</a>. To limit repeated submissions, the server uses your IP address temporarily, without storing it.</li>
  <li><strong>Legal basis</strong>: your consent, which you give with the form's checkbox. You can withdraw it by asking us to delete your request.</li>
  <li><strong>How long</strong>: the email is kept for as long as needed to handle your request.</li>
  <li><strong>Your rights</strong>: you can ask for access to, correction or deletion of your data by writing through the same form or replying to the email you receive.</li>
</ul>

<h2 id="controller">Controller and contact</h2>
<p>Data controller: ${controllerSpan()}, developer of ShareOn, acting in a personal capacity. For privacy questions or to exercise your rights, use the <a href="/en/help">help form</a>.</p>

<h2 id="complaints">Complaints</h2>
<p>If you believe that the processing of your personal data infringes the GDPR, you can lodge a complaint with a supervisory authority, without prejudice to any other remedy. In particular, you can contact the authority in the Member State where you usually live, where you work, or where the alleged infringement took place. If the Spanish Data Protection Agency (AEPD) is the relevant authority, see its <a href="https://www.aepd.es/preguntas-frecuentes/13-reclamaciones/FAQ-1301-como-puedo-interponer-una-reclamacion-si-han-vulnerado-mis-datos-de-caracter-personal" hreflang="es">guide to lodging a complaint</a> (in Spanish).</p>
`,
  },
];

// Confirmation after sending the form (not indexable; not in the sitemap or the menu).
export const helpSent = {
  title: "Message sent",
  description: "Your message has been sent to the Shareon team through the help form on this website.",
  h1: "Message sent",
  body: `<p>Thank you. Your message has been sent to the Shareon team. If we can help or need more details, we will write to the email address you gave.</p>
<p class="muted">Shareon does not offer a formal support service or response times.</p>
<p><a href="/en/">Back to the home page</a> · <a href="/en/help">Send another message</a></p>`,
};

export const notFound = {
  title: "Page not found",
  h1: "Page not found",
  body: `<p>This address does not exist or has changed. Go back to the <a href="/en/">home page</a> or see <a href="/en/for-it">For IT</a>, <a href="/en/protocols">Protocols</a> or <a href="/en/security">Security</a>.</p>`,
};
