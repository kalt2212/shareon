#!/usr/bin/env python3
"""Builds the signed ShareOn bundle on the owner's Mac and publishes it on Google Play.

Usage: docs/play-release.md. Only the Python 3.9+ standard library, plus git, gh, openssl and a JDK 17.

Rules this file must keep:
- It only ever touches app.shareon.
- publish refuses unless the checkout is the clean head of android with every check green, and it
  builds a fresh clone of that commit, so no other file of the Mac can get into the bundle.
- Nothing changes on Google Play until the edit is committed; any error before that deletes the edit.
- No secret is printed, written to disk or passed on a command line, and no path of the Mac is printed.
"""
import argparse
import base64
import fcntl
import json
import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

PACKAGE = "app.shareon"
GITHUB_REPO = "kalt2212/shareon"
BRANCH = "android"
REQUIRED_WORKFLOWS = (".github/workflows/ci.yml", ".github/workflows/security-post-merge.yml")
REQUIRED_STATUSES = ("ci/circleci: qa-android",)
PRODUCTION = "production"
API = "https://androidpublisher.googleapis.com"
TOKEN_URL = "https://oauth2.googleapis.com/token"
SCOPE = "https://www.googleapis.com/auth/androidpublisher"
KEY_ENV = "SHAREON_PLAY_KEY"
KEYSTORE_ENV = "SHAREON_KEYSTORE_DIR"
AAB = "app/build/outputs/bundle/release/app-release.aab"
MAX_NOTES = 500
SHA_IN_NAME = 12
OAUTH_KEYS = {  # oauth.properties key -> variable, as in app/build.gradle.kts
    "dropbox.appKey": "SHAREON_DROPBOX_APP_KEY",
    "onedrive.clientId": "SHAREON_ONEDRIVE_CLIENT_ID",
    "box.clientId": "SHAREON_BOX_CLIENT_ID",
    "box.clientSecret": "SHAREON_BOX_CLIENT_SECRET",
    "google.enabled": "SHAREON_GDRIVE_ENABLED",
}


class ReleaseError(Exception):
    """A refusal or failure with a message that is safe to print."""


def redact(text):
    """Hides the home folder, which carries the name of the user."""
    for home in {str(Path.home()), str(Path.home().resolve())}:
        text = text.replace(home, "~")
    return text


def say(text, file=None):
    """The only way out to the terminal."""
    print(redact(str(text)), file=file or sys.stdout, flush=True)


def run(args, cwd=None, env=None, what=None):
    """Runs a command and returns its output. The error never includes the environment."""
    try:
        done = subprocess.run([str(a) for a in args], cwd=cwd, env=env, text=True,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    except OSError as e:
        raise ReleaseError(f"No se puede ejecutar {Path(args[0]).name}: {e.strerror}")
    if done.returncode != 0:
        detail = (done.stderr or done.stdout).strip()[-500:]
        raise ReleaseError(f"{what or Path(args[0]).name} ha fallado: {detail}")
    return done.stdout


# --- Commit and CI -----------------------------------------------------------------------------

def github(path):
    return json.loads(run(["gh", "api", f"repos/{GITHUB_REPO}/{path}"], what="La consulta a GitHub"))


def check_ci(sha, gh=github):
    """Refuses unless every push check of this exact commit finished in green."""
    data = gh(f"actions/runs?head_sha={sha}&event=push&per_page=100")
    if data["total_count"] > len(data["workflow_runs"]):
        raise ReleaseError("Hay demasiadas ejecuciones de CI para comprobarlas todas.")
    latest = {}
    for r in data["workflow_runs"]:
        if r["head_sha"] != sha or r["head_branch"] != BRANCH:
            continue
        if r["path"] not in latest or r["id"] > latest[r["path"]]["id"]:
            latest[r["path"]] = r
    problems = [f"{p}: no se ha ejecutado" for p in REQUIRED_WORKFLOWS if p not in latest]
    problems += [f"{p}: {r['conclusion'] or r['status']}" for p, r in sorted(latest.items())
                 if r["status"] != "completed" or r["conclusion"] != "success"]

    status = gh(f"commits/{sha}/status?per_page=100")
    if status["total_count"] > len(status["statuses"]):
        raise ReleaseError("Hay demasiados estados de commit para comprobarlos todos.")
    states = {s["context"]: s["state"] for s in status["statuses"]}
    problems += [f"{c}: no se ha ejecutado" for c in REQUIRED_STATUSES if c not in states]
    problems += [f"{c}: {s}" for c, s in sorted(states.items()) if s != "success"]

    if gh("issues?labels=security-gate&state=open&per_page=1"):
        problems.append("hay una incidencia security-gate abierta (CONTRIBUTING.md)")
    if problems:
        raise ReleaseError(f"El CI de {sha[:SHA_IN_NAME]} no está en verde:\n  - " + "\n  - ".join(problems))


def check_commit(repo, gh=github):
    """Returns the commit when the checkout is the clean, green head of android."""
    # What gets built is a clean clone. This only avoids surprises with changes left out of it.
    if run(["git", "status", "--porcelain", "--untracked-files=all"], cwd=repo).strip():
        raise ReleaseError("Hay cambios sin confirmar en la copia de trabajo: no entrarían en la versión.")
    head = run(["git", "rev-parse", "HEAD"], cwd=repo).strip()
    remote = gh(f"commits/{BRANCH}")["sha"]
    if head != remote:
        raise ReleaseError(f"El commit {head[:SHA_IN_NAME]} no es la cabeza de {BRANCH} ({remote[:SHA_IN_NAME]}).")
    check_ci(head, gh)
    return head


def clean_clone(repo, sha, folder):
    """Checks out exactly that commit in a new clone: no ignored, hidden or modified file of repo gets in."""
    # No user or system git configuration, hooks or templates: they could add or change files.
    env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
    env.update(GIT_CONFIG_GLOBAL="/dev/null", GIT_CONFIG_NOSYSTEM="1")
    clone = Path(folder).resolve() / "shareon"
    # --no-local goes through the git protocol, which checks the hash of every object.
    run(["git", "clone", "--quiet", "--no-local", "--no-checkout", "--template=", repo, clone], env=env, what="El clon limpio")
    run(["git", "checkout", "--quiet", "--detach", sha], cwd=clone, env=env, what="El clon limpio")
    extra = run(["git", "status", "--porcelain", "--untracked-files=all", "--ignored"], cwd=clone, env=env).strip()
    if extra or run(["git", "rev-parse", "HEAD"], cwd=clone, env=env).strip() != sha:
        raise ReleaseError("El clon limpio no coincide con el commit comprobado.")
    return clone


# --- Signed build ------------------------------------------------------------------------------

def read_properties(path):
    """Reads key=value lines like java.util.Properties, without its escapes."""
    values = {}
    for line in path.read_text(encoding="latin-1").splitlines():
        line = line.lstrip()
        if not line or line[0] in "#!" or "=" not in line:
            continue
        key, value = line.split("=", 1)
        if "\\" in line:
            raise ReleaseError(f"{path.name}: el valor de {key.strip()} lleva una barra invertida; usa las variables SHAREON_*.")
        values[key.strip()] = value.lstrip()
    return values


def signing_env(project, keystore_dir, env):
    """The SHAREON_* variables that app/build.gradle.kts reads to sign the release built in project."""
    props_file = keystore_dir / "keystore.properties"
    props = read_properties(props_file) if props_file.is_file() else {}
    store = keystore_dir / (env.get("SHAREON_STORE_FILE") or props.get("storeFile") or "shareon-upload.jks")
    if not store.is_file():
        raise ReleaseError(f"No está el almacén de firma {store.name} en la carpeta de --keystore-dir.")
    out = {
        # The build script resolves this against <project>/keystore/. The keystore is never copied.
        "SHAREON_STORE_FILE": os.path.relpath(store.resolve(), project.resolve() / "keystore"),
        "SHAREON_KEY_ALIAS": env.get("SHAREON_KEY_ALIAS") or props.get("keyAlias") or "shareon",
    }
    for var, key in (("SHAREON_STORE_PASSWORD", "storePassword"), ("SHAREON_KEY_PASSWORD", "keyPassword")):
        value = env.get(var) or props.get(key)
        if not value:
            raise ReleaseError(f"Falta {key} en {props_file.name} (o la variable {var}).")
        out[var] = value
    return store, out


def find_java(env):
    candidates = [env.get("JAVA_HOME"), "/opt/homebrew/opt/openjdk@17", "/usr/local/opt/openjdk@17"]
    for home in filter(None, candidates):
        java = Path(home) / "bin/java"
        if java.is_file():
            done = subprocess.run([str(java), "-version"], capture_output=True, text=True)
            if re.search(r'version "17[."]', done.stderr):
                return Path(home)
    raise ReleaseError("No hay un JDK 17 (brew install openjdk@17, o JAVA_HOME).")


def find_sdk(repo, env):
    # AGP reads local.properties first.
    local = repo / "local.properties"
    sdk = read_properties(local).get("sdk.dir") if local.is_file() else None
    sdk = repo / (sdk or env.get("ANDROID_HOME") or Path.home() / "Library/Android/sdk")
    api = re.search(r"compileSdk\s*=\s*(\d+)", (repo / "app/build.gradle.kts").read_text()).group(1)
    if not (sdk / f"platforms/android-{api}/android.jar").is_file():
        raise ReleaseError(f"No está el SDK de Android con la plataforma {api} (local.properties, ANDROID_HOME o la carpeta de Android Studio).")
    return sdk


def cloud_env(repo, env):
    """The SHAREON_* variables with the cloud keys: the clean clone has no oauth.properties."""
    path = repo / "oauth.properties"
    props = read_properties(path) if path.is_file() else {}
    return {var: env.get(var, props.get(key, "")) for key, var in OAUTH_KEYS.items()}


def cloud_providers(values):
    return [key.split(".")[0] for key, var in OAUTH_KEYS.items()
            if key != "box.clientSecret" and (values[var] == "true" if key == "google.enabled" else values[var])]


def check_cloud(repo, env, without_cloud):
    found = cloud_providers(cloud_env(repo, env))
    if not found and not without_cloud:
        raise ReleaseError("No hay oauth.properties ni variables SHAREON_* de Dropbox, OneDrive, Box o Google Drive: la "
                           "versión saldría sin esas cuentas. Añádelas, o usa --without-cloud si es lo que quieres.")
    return found


def fingerprints(output):
    return set(re.findall(r"SHA256:\s*([0-9A-F:]{95})", output))


def store_fingerprint(java, store, signing):
    out = run([java / "bin/keytool", "-list", "-v", "-keystore", store, "-alias", signing["SHAREON_KEY_ALIAS"],
               "-storepass:env", "SHAREON_STORE_PASSWORD"], env={**os.environ, **signing}, what="La lectura del almacén de firma")
    found = fingerprints(out)
    if not found:
        raise ReleaseError("El almacén de firma no tiene el certificado esperado.")
    return found


def check_signature(java, aab, expected):
    # -strict adds up bits: 1 failed, 16 unsigned entries. Others are expected: an upload key is
    # self-signed (4). An unsigned file can exit with 0, so the certificate is compared as well.
    code = subprocess.run([str(java / "bin/jarsigner"), "-verify", "-strict", str(aab)], capture_output=True).returncode
    if code < 0 or code & (1 | 16):
        raise ReleaseError("La firma del bundle no es válida o no cubre todos sus ficheros.")
    if fingerprints(run([java / "bin/keytool", "-printcert", "-jarfile", aab], what="keytool")) != expected:
        raise ReleaseError("El bundle no está firmado con la clave de subida.")


def gradle_command(heap_mb):
    # The project asks for 4 GB plus a Kotlin daemon; this keeps a build inside an 8 GB Mac.
    return ["./gradlew", ":app:bundleRelease", "--no-daemon", "--no-build-cache", "--max-workers=2", "--console=plain",
            f"-Dorg.gradle.jvmargs=-Xmx{heap_mb}m -Dfile.encoding=UTF-8",
            "-Pkotlin.compiler.execution.strategy=in-process"]


def build(project, java, sdk, release_env, heap_mb):
    aab = project / AAB
    if aab.exists():
        aab.unlink()  # never upload the bundle of an earlier build
    env = {k: v for k, v in os.environ.items() if k != KEY_ENV}  # Gradle runs third-party code
    env.update(release_env, JAVA_HOME=str(java), ANDROID_HOME=str(sdk))
    with subprocess.Popen(gradle_command(heap_mb), cwd=project, env=env, text=True, errors="replace",
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as gradle:
        for line in gradle.stdout:
            say(line.rstrip("\n"))
    if gradle.returncode != 0 or not aab.is_file():
        raise ReleaseError("La compilación release ha fallado.")
    return aab


def app_version(repo):
    text = (repo / "app/build.gradle.kts").read_text()
    code = re.search(r"versionCode\s*=\s*(\d+)", text)
    name = re.search(r'versionName\s*=\s*"([^"]+)"', text)
    if not code or not name:
        raise ReleaseError("No se encuentra versionCode o versionName en app/build.gradle.kts.")
    return int(code.group(1)), name.group(1)


def release_notes(repo):
    notes = []
    for path in sorted((repo / "whatsnew").glob("*/default.txt")):
        text = path.read_text(encoding="utf-8").strip()
        if len(text) > MAX_NOTES:
            raise ReleaseError(f"Las notas de {path.parent.name} pasan de {MAX_NOTES} caracteres.")
        if text:
            notes.append({"language": path.parent.name, "text": text})
    if not notes:
        raise ReleaseError("No hay notas de la versión en whatsnew/.")
    return notes


# --- Release plans (pure functions: current releases of a track -> new list) --------------------

def fraction(percent):
    return round(percent / 100, 6)


def percent_of(release):
    return round(release.get("userFraction", 0) * 100, 4)


def active_rollout(releases):
    found = [r for r in releases if r["status"] in ("inProgress", "halted")]
    if len(found) != 1:
        raise ReleaseError("No hay un despliegue escalonado en curso o detenido en producción."
                           if not found else "Hay más de un despliegue escalonado: resuélvelo en Play Console.")
    return found[0]


def plan_release(track, releases, version_code, name, notes, percent):
    """Adds a version to a track. Production always starts as a staged rollout."""
    if track == PRODUCTION and percent is None:
        raise ReleaseError("En producción hay que indicar --rollout con el porcentaje inicial.")
    if track != PRODUCTION and percent is not None:
        raise ReleaseError("--rollout solo se usa en producción.")
    if any(r["status"] == "inProgress" for r in releases):
        raise ReleaseError("Ya hay un despliegue en curso en ese canal: complétalo o detenlo antes.")
    codes = [int(c) for r in releases if r["status"] != "draft" for c in r.get("versionCodes", [])]
    if codes and version_code <= max(codes):
        raise ReleaseError(f"El canal ya tiene la versión {max(codes)}; la {version_code} no es más nueva.")
    new = {"name": name, "versionCodes": [str(version_code)], "releaseNotes": notes, "status": "completed"}
    keep = [r for r in releases if r["status"] == "draft"]
    if percent is not None:
        new.update(status="inProgress", userFraction=fraction(percent))
        # The users outside the rollout stay on the completed release, so it has to stay in the track.
        keep += [r for r in releases if r["status"] == "completed"]
        if not any(r["status"] == "completed" for r in keep):
            raise ReleaseError("Producción no tiene una versión completa sobre la que escalonar.")
    return [new] + keep


def plan_rollout(releases, percent, resume):
    current = active_rollout(releases)
    halted = current["status"] == "halted"
    if halted and not resume:
        raise ReleaseError("El despliegue está detenido. Añade --resume si quieres reanudarlo.")
    if percent < percent_of(current) or (percent == percent_of(current) and not halted):
        raise ReleaseError(f"El despliegue ya está al {percent_of(current):g} %; el porcentaje solo puede subir.")
    new = {k: v for k, v in current.items() if k != "userFraction"}
    if percent == 100:
        if "countryTargeting" in current:
            raise ReleaseError("El despliegue está limitado a unos países y completarlo lo abriría a todos: hazlo en Play Console.")
        new["status"] = "completed"
        return [new] + [r for r in releases if r["status"] == "draft"]
    new.update(status="inProgress", userFraction=fraction(percent))
    return [new if r is current else r for r in releases]


def plan_halt(releases):
    current = active_rollout(releases)
    if current["status"] == "halted":
        raise ReleaseError("El despliegue ya está detenido.")
    # Google only takes countryTargeting in a release that is inProgress.
    halted = {**{k: v for k, v in current.items() if k != "countryTargeting"}, "status": "halted"}
    return [halted if r is current else r for r in releases]


def describe(release):
    text = f"{release['status']}  {','.join(release.get('versionCodes', [])) or '-'}  {release.get('name', '')}"
    return text + (f"  {percent_of(release):g} %" if "userFraction" in release else "")


# --- Google Play Developer API -----------------------------------------------------------------

def load_key(path, repo):
    path = Path(path).expanduser().resolve()
    if repo.resolve() in path.parents:
        raise ReleaseError("La llave de la cuenta de servicio no puede estar dentro del repositorio.")
    if not path.is_file():
        raise ReleaseError("No está la llave de la cuenta de servicio en la ruta indicada.")
    if stat.S_IMODE(path.stat().st_mode) & 0o077:
        raise ReleaseError("Otros usuarios pueden leer la llave: ponle permisos con chmod 600.")
    try:
        key = json.loads(path.read_text(encoding="utf-8"))
        return {k: key[k] for k in ("client_email", "private_key")}
    except (ValueError, KeyError, TypeError):
        # "from None": the original error can quote the file.
        raise ReleaseError("La llave no es un JSON de cuenta de servicio.") from None


def b64url(data):
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def sign_rs256(message, private_key):
    # The key goes to openssl through a pipe, so it never touches the disk or the arguments.
    read, write = os.pipe()
    try:
        os.write(write, private_key.encode())
        os.close(write)
        done = subprocess.run(["/usr/bin/openssl", "dgst", "-sha256", "-sign", f"/dev/fd/{read}"], input=message,
                              pass_fds=(read,), stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    finally:
        os.close(read)
    if done.returncode != 0:
        raise ReleaseError("No se puede firmar con la llave de la cuenta de servicio.")
    return done.stdout


def make_jwt(key, now):
    head = b64url(json.dumps({"alg": "RS256", "typ": "JWT"}).encode())
    claims = {"iss": key["client_email"], "scope": SCOPE, "aud": TOKEN_URL, "iat": now, "exp": now + 3600}
    unsigned = f"{head}.{b64url(json.dumps(claims).encode())}"
    return f"{unsigned}.{b64url(sign_rs256(unsigned.encode(), key['private_key']))}"


def http(method, url, body=None, headers=None, timeout=60):
    request = urllib.request.Request(url, data=body, method=method, headers=headers or {})
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read()
    except urllib.error.HTTPError as e:
        try:
            error = json.loads(e.read())
            detail = error["error"]["message"] if isinstance(error["error"], dict) else error.get("error_description", error["error"])
        except (ValueError, KeyError, TypeError, AttributeError):
            detail = "sin detalle"
        raise ReleaseError(f"Google ha respondido {e.code}: {detail}") from None
    except OSError as e:  # URLError and timeouts
        raise ReleaseError(f"Sin respuesta de Google: {getattr(e, 'reason', e)}") from None
    return json.loads(raw) if raw else {}


class PlayApi:
    def __init__(self, key, send=http):
        self.send = send
        form = {"grant_type": "urn:ietf:params:oauth:grant-type:jwt-bearer", "assertion": make_jwt(key, int(time.time()))}
        reply = send("POST", TOKEN_URL, urllib.parse.urlencode(form).encode(),
                     {"Content-Type": "application/x-www-form-urlencoded"})
        self.auth = {"Authorization": "Bearer " + reply["access_token"]}

    def call(self, method, path, body=None, prefix=""):
        url = f"{API}{prefix}/androidpublisher/v3/applications/{PACKAGE}/edits{path}"
        headers, timeout = dict(self.auth), 60
        if isinstance(body, bytes):
            headers["Content-Type"], timeout = "application/octet-stream", 600
        elif body is not None:
            headers["Content-Type"], body = "application/json", json.dumps(body).encode()
        elif method == "POST":
            body = b""
        return self.send(method, url, body, headers, timeout)


class Edit:
    """A Google Play edit. Leaving the block without commit() deletes it, so nothing is published.

    Google keeps one open edit per account and app: a new one invalidates the previous one. The
    lock stops two runs of this script on the Mac from breaking each other.
    """
    lock_path = Path(tempfile.gettempdir()) / "shareon-play-release.lock"

    def __init__(self, api):
        self.api, self.open = api, False

    def __enter__(self):
        self.lock = open(self.lock_path, "w")
        try:
            fcntl.flock(self.lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            self.id = self.api.call("POST", "", {})["id"]
        except BaseException as e:
            self.lock.close()
            if isinstance(e, BlockingIOError):
                raise ReleaseError("Otra orden de este script está usando Google Play: espera a que termine.") from None
            raise
        self.open = True
        return self

    def __exit__(self, *_):
        try:
            if self.open:
                self.api.call("DELETE", f"/{self.id}")
        except ReleaseError as e:
            say(f"Aviso: no se ha podido borrar la edición sin confirmar ({e}). Caduca sola.", sys.stderr)
        finally:
            self.lock.close()

    def tracks(self):
        return {t["track"]: t.get("releases", []) for t in self.api.call("GET", f"/{self.id}/tracks").get("tracks", [])}

    def releases(self, track):
        tracks = self.tracks()
        if track not in tracks:
            raise ReleaseError(f"No existe el canal {track}. Canales: {', '.join(sorted(tracks))}")
        return tracks[track]

    def version_codes(self):
        bundles = self.api.call("GET", f"/{self.id}/bundles").get("bundles", [])
        codes = {int(b["versionCode"]) for b in bundles}
        return codes | {int(c) for rs in self.tracks().values() for r in rs for c in r.get("versionCodes", [])}

    def upload(self, aab):
        return self.api.call("POST", f"/{self.id}/bundles?uploadType=media", aab.read_bytes(), prefix="/upload")["versionCode"]

    def set_track(self, track, releases):
        self.api.call("PUT", f"/{self.id}/tracks/{urllib.parse.quote(track, safe='')}", {"track": track, "releases": releases})

    def commit(self):
        self.api.call("POST", f"/{self.id}:validate")
        self.open = False
        try:
            # Google's default cancels whatever is in review; this fails instead.
            self.api.call("POST", f"/{self.id}:commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW")
        except ReleaseError as e:
            raise ReleaseError(f"{e}\nLa confirmación ha fallado o no ha respondido: mira el estado con «status» antes de repetir.")


# --- Commands ----------------------------------------------------------------------------------

def connect(args):
    if not args.key:
        raise ReleaseError(f"Indica la llave con --key o con la variable {KEY_ENV}.")
    return PlayApi(load_key(args.key, args.repo))


def keystore_dir(args):
    return Path(args.keystore_dir).expanduser().resolve() if args.keystore_dir else args.repo / "keystore"


def check_new_version(edit, track, code, percent):
    """Fails before the build when Play would reject the version."""
    used = edit.version_codes()
    if code in used:
        raise ReleaseError(f"La versión {code} ya está en Google Play: sube versionCode, o usa «promote» para pasarla de canal.")
    if used and code < max(used):
        raise ReleaseError(f"Google Play ya tiene la versión {max(used)}; la {code} no es más nueva.")
    plan_release(track, edit.releases(track), code, "", [], percent)


def cmd_check(args):
    """Tells what is missing. Opens an edit only to read, and deletes it."""
    env, ok = os.environ, True

    def signing_ok():
        store, signing = signing_env(args.repo, keystore_dir(args), env)
        return f"{store.name}, huella {min(store_fingerprint(find_java(env), store, signing))[:23]}…"

    def play_ok():
        with Edit(connect(args)) as edit:
            return f"{len(edit.tracks())} canales, última versión {max(edit.version_codes(), default='ninguna')}"

    steps = (("Commit y CI", lambda: check_commit(args.repo)[:SHA_IN_NAME]), ("JDK 17", lambda: "instalado" if find_java(env) else ""),
             ("SDK de Android", lambda: "instalado" if find_sdk(args.repo, env) else ""), ("Firma", signing_ok),
             ("Cuentas en la nube", lambda: ", ".join(check_cloud(args.repo, env, False))),
             ("Notas de la versión", lambda: ", ".join(n["language"] for n in release_notes(args.repo))),
             ("Acceso a Google Play", play_ok))
    for label, step in steps:
        try:
            say(f"OK     {label}: {step()}")
        except ReleaseError as e:
            ok = False
            say(f"FALTA  {label}: {e}")
    return 0 if ok else 1


def cmd_status(args):
    with Edit(connect(args)) as edit:
        for track, releases in sorted(edit.tracks().items()):
            say(track)
            for r in releases:
                say(f"  {describe(r)}")


def cmd_publish(args):
    sha = check_commit(args.repo)
    with tempfile.TemporaryDirectory(prefix="shareon-play-") as folder:
        publish_commit(args, sha, clean_clone(args.repo, sha, folder))


def publish_commit(args, sha, project):
    """Builds and publishes the clean clone. args.repo only gives the local settings from here on."""
    env = os.environ
    code, version = app_version(project)
    notes = release_notes(project)
    providers = check_cloud(args.repo, env, args.without_cloud)
    java, sdk = find_java(env), find_sdk(args.repo, env)
    store, signing = signing_env(project, keystore_dir(args), env)
    expected = store_fingerprint(java, store, signing)
    if not args.build_only:
        with Edit(connect(args)) as edit:
            check_new_version(edit, args.track, code, args.rollout)
    name = f"{version} ({code}) {sha[:SHA_IN_NAME]}"
    say(f"Versión {name} → {args.track}. Cuentas en la nube: {', '.join(providers) or 'ninguna'}")
    for n in notes:
        say(f"Notas {n['language']}: {n['text']}")

    aab = build(project, java, sdk, {**signing, **cloud_env(args.repo, env)}, args.gradle_heap)
    check_signature(java, aab, expected)
    if args.build_only:
        (args.repo / AAB).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(aab, args.repo / AAB)
        say(f"Bundle firmado en {AAB}. No se ha subido nada.")
        return
    if check_commit(args.repo) != sha:  # the build takes minutes; android may have moved
        raise ReleaseError("El commit ha cambiado durante la compilación.")
    with Edit(connect(args)) as edit:
        check_new_version(edit, args.track, code, args.rollout)
        uploaded = edit.upload(aab)
        if int(uploaded) != code:
            raise ReleaseError(f"Google Play ha leído la versión {uploaded} y se esperaba la {code}.")
        edit.set_track(args.track, plan_release(args.track, edit.releases(args.track), code, name, notes, args.rollout))
        edit.commit()
    say(f"Publicado: {name} en {args.track}" + (f" al {args.rollout:g} %" if args.rollout else ""))


def commit_of(release, gh=github):
    """The full commit that publish wrote in the release name, still part of android."""
    match = re.search(rf"\) ([0-9a-f]{{{SHA_IN_NAME}}})$", release.get("name", ""))
    if not match:
        raise ReleaseError("La versión no la subió este script: su nombre no lleva el commit y no se puede comprobar su CI.")
    if gh(f"compare/{match.group(1)}...{BRANCH}")["status"] not in ("ahead", "identical"):
        raise ReleaseError(f"El commit {match.group(1)} no está en {BRANCH}.")
    return gh(f"commits/{match.group(1)}")["sha"]


def cmd_promote(args):
    if args.source == args.track:
        raise ReleaseError("El canal de origen y el de destino son el mismo.")
    with Edit(connect(args)) as edit:
        done = [r for r in edit.releases(args.source) if r["status"] == "completed"]
        if len(done) != 1 or len(done[0].get("versionCodes", [])) != 1:
            raise ReleaseError(f"El canal {args.source} no tiene una única versión completa que pasar.")
        release = done[0]
        check_ci(commit_of(release))
        edit.set_track(args.track, plan_release(args.track, edit.releases(args.track), int(release["versionCodes"][0]),
                                                release["name"], release.get("releaseNotes", []), args.rollout))
        edit.commit()
    say(f"Publicado: {release['name']} en {args.track}" + (f" al {args.rollout:g} %" if args.rollout else ""))


def change_production(args, plan):
    with Edit(connect(args)) as edit:
        releases = plan(edit.releases(PRODUCTION))
        edit.set_track(PRODUCTION, releases)
        edit.commit()
    say("Producción:")
    for r in releases:
        say(f"  {describe(r)}")


def cmd_rollout(args):
    change_production(args, lambda releases: plan_rollout(releases, args.percent, args.resume))


def cmd_halt(args):
    def plan(releases):
        if any("countryTargeting" in r for r in releases if r["status"] == "inProgress"):
            say("Aviso: el despliegue estaba limitado a unos países; --resume lo reanudaría en todos.")
        return plan_halt(releases)
    try:
        change_production(args, plan)
    except ReleaseError as e:
        raise ReleaseError(f"{e}\nSi el despliegue sigue en marcha, detenlo ahora desde Play Console.") from None


def percentage(top_included):
    def parse(text):
        try:
            value = float(text)
        except ValueError:
            raise argparse.ArgumentTypeError("tiene que ser un número")
        if round(value, 2) != value:
            raise argparse.ArgumentTypeError("admite dos decimales como máximo")
        if not (0.01 <= value < 100 or (top_included and value == 100)):
            raise argparse.ArgumentTypeError("tiene que estar entre 0.01 y " + ("100" if top_included else "99.99"))
        return value
    return parse


def parser():
    p = argparse.ArgumentParser(description="Compila ShareOn firmado y lo publica en Google Play.")
    p.add_argument("--key", default=os.environ.get(KEY_ENV), help=f"llave JSON de la cuenta de servicio (o {KEY_ENV})")
    p.add_argument("--repo", type=lambda s: Path(s).expanduser().resolve(), default=Path(__file__).resolve().parent.parent,
                   help="clon del repositorio (por defecto, el de este script)")
    p.add_argument("--keystore-dir", default=os.environ.get(KEYSTORE_ENV),
                   help=f"carpeta con el almacén y keystore.properties (o {KEYSTORE_ENV}; por defecto, keystore/ del clon)")
    sub = p.add_subparsers(dest="command", required=True)
    sub.add_parser("check", help="dice qué falta en este Mac, sin publicar nada").set_defaults(run=cmd_check)
    sub.add_parser("status", help="muestra las versiones de cada canal").set_defaults(run=cmd_status)

    s = sub.add_parser("publish", help="compila, firma y sube la cabeza de android")
    s.add_argument("--track", default="internal", help="internal (por defecto), alpha, beta, production u otro canal")
    s.add_argument("--rollout", type=percentage(False), help="porcentaje inicial; obligatorio en producción")
    s.add_argument("--without-cloud", action="store_true", help="acepta una versión sin claves de Dropbox, OneDrive, Box ni Google Drive")
    s.add_argument("--build-only", action="store_true", help="compila y comprueba la firma, sin subir nada")
    s.add_argument("--gradle-heap", type=int, default=2048, metavar="MB", help="memoria de Gradle (por defecto 2048)")
    s.set_defaults(run=cmd_publish)

    s = sub.add_parser("promote", help="pasa a otro canal una versión ya subida con este script")
    s.add_argument("--from", dest="source", default="internal", help="canal de origen (por defecto internal)")
    s.add_argument("--track", required=True, help="canal de destino")
    s.add_argument("--rollout", type=percentage(False), help="porcentaje inicial; obligatorio en producción")
    s.set_defaults(run=cmd_promote)

    s = sub.add_parser("rollout", help="amplía el despliegue de producción")
    s.add_argument("percent", type=percentage(True), help="nuevo porcentaje; 100 lo completa")
    s.add_argument("--resume", action="store_true", help="reanuda un despliegue detenido")
    s.set_defaults(run=cmd_rollout)

    sub.add_parser("halt", help="detiene el despliegue de producción").set_defaults(run=cmd_halt)
    return p


def main(argv=None):
    args = parser().parse_args(argv)
    try:
        if args.command in ("publish", "promote") and (args.track == PRODUCTION) != (args.rollout is not None) \
                and not getattr(args, "build_only", False):
            raise ReleaseError("--rollout es obligatorio en producción y no se usa en los demás canales.")
        return args.run(args) or 0
    except ReleaseError as e:
        say(f"ERROR: {e}", sys.stderr)
        return 1
    except Exception as e:  # a traceback would show the paths of the Mac
        say(f"ERROR inesperado: {type(e).__name__}: {e}", sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
