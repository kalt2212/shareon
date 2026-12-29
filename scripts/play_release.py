#!/usr/bin/env python3
"""Signs on the owner's Mac the ShareOn bundle that CircleCI built, and publishes it on Google Play.

Usage: docs/play-release.md. Only the Python 3.9+ standard library, plus git, gh, openssl and a JDK 17.

Rules this file must keep:
- It only ever touches app.shareon.
- publish refuses unless the checkout is the clean head of android with every check green. The bundle
  comes from the CircleCI build of that same commit, so no file of the Mac can get into it.
- The signing key and the Google Play key never leave the Mac.
- Nothing changes on Google Play until the edit is committed; any error before that deletes the edit.
- No secret is printed, written to disk or passed on a command line, and no path of the Mac is printed.
"""
import argparse
import base64
import fcntl
import hashlib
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
import zipfile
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
CIRCLECI = "https://circleci.com/api/v2"
PROJECT = f"{CIRCLECI}/project/gh/{GITHUB_REPO}"
ARTIFACTS = "https://output.circle-artifacts.com/"
CONFIG = ".circleci/config.yml"
BUILD_TAG = "release-build-"  # as in .circleci/config.yml
PIPELINE_PAGES = 5
AAB = "app/build/outputs/bundle/release/app-release.aab"
MAX_NOTES = 500
SHA_IN_NAME = 12
CLOUDS = ("dropbox", "onedrive", "box", "google")  # as release.json names them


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
    # What gets published is the commit. This only avoids surprises with changes left out of it.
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


# --- Release bundle from CircleCI ----------------------------------------------------------------

def fetch(url):
    """Reads a public address of CircleCI. No credentials: the project is public."""
    try:
        with urllib.request.urlopen(url, timeout=120) as response:
            return response.read()
    except urllib.error.HTTPError as e:
        raise ReleaseError(f"CircleCI ha respondido {e.code}.") from None
    except OSError as e:  # URLError and timeouts
        raise ReleaseError(f"Sin respuesta de CircleCI: {getattr(e, 'reason', e)}") from None


def build_tag(sha):
    return BUILD_TAG + sha[:SHA_IN_NAME]


def find_build(sha, config):
    """The addresses of the files of the last green release build of that exact commit.

    CircleCI, not the files, says which commit and which configuration it ran.
    """
    def api(url):
        return json.loads(fetch(url))

    token = ""
    for _ in range(PIPELINE_PAGES):
        page = api(f"{PROJECT}/pipeline{token}")
        for pipeline in page["items"]:  # newest first
            if pipeline["vcs"].get("revision") != sha or pipeline["vcs"].get("tag") != build_tag(sha):
                continue
            # CircleCI can also run a configuration that is not in the repository.
            if api(f"{CIRCLECI}/pipeline/{pipeline['id']}/config")["source"].strip() != config.strip():
                raise ReleaseError("CircleCI no compiló con el .circleci/config.yml de ese commit.")
            for workflow in api(f"{CIRCLECI}/pipeline/{pipeline['id']}/workflow")["items"]:
                if workflow["name"] != "release" or workflow["status"] != "success":
                    continue
                for job in api(f"{CIRCLECI}/workflow/{workflow['id']}/job")["items"]:
                    if job["name"] == "release-bundle" and job["status"] == "success":
                        files = api(f"{PROJECT}/{job['job_number']}/artifacts")["items"]
                        return {f["path"]: f["url"] for f in files if f["url"].startswith(ARTIFACTS)}
        if not page.get("next_page_token"):
            break
        token = "?page-token=" + urllib.parse.quote(page["next_page_token"], safe="")
    raise ReleaseError(f"No hay una compilación en verde de {sha[:SHA_IN_NAME]} en CircleCI: lánzala con «build» y espera a que termine.")


def build_info(sha, files):
    """What the build says about itself: the hash of the bundle and the cloud accounts it includes."""
    if not {"release/release.json", "release/app-release.aab"} <= set(files):
        raise ReleaseError("La compilación de CircleCI ya no tiene sus ficheros (caducan): repítela en CircleCI.")
    try:
        info = json.loads(fetch(files["release/release.json"]))
        commit, digest, cloud = info["commit"], info["sha256"], [c for c in CLOUDS if c in info["cloud"]]
    except (ValueError, KeyError, TypeError):
        raise ReleaseError("CircleCI ha dado un release.json que no se entiende.") from None
    if commit != sha:
        raise ReleaseError("El bundle de CircleCI es de otro commit.")
    return digest, cloud


def download_bundle(sha, files, digest, folder):
    data = fetch(files["release/app-release.aab"])
    if hashlib.sha256(data).hexdigest() != digest:
        raise ReleaseError("El bundle descargado no coincide con el hash de CircleCI.")
    path = Path(folder) / "unsigned.aab"
    path.write_bytes(data)
    try:
        with zipfile.ZipFile(path) as bundle:
            # The Android Gradle plugin writes here the commit it built.
            origin = bundle.read("base/root/META-INF/version-control-info.textproto").decode()
    except (zipfile.BadZipFile, KeyError, UnicodeDecodeError):
        raise ReleaseError("El bundle descargado no dice de qué commit sale.") from None
    if re.findall(r'revision:\s*"([^"]*)"', origin) != [sha]:
        raise ReleaseError("El bundle descargado se compiló desde otro commit.")
    return path


def check_cloud(found, without_cloud):
    if not found and not without_cloud:
        raise ReleaseError("El bundle de CircleCI no lleva claves de Dropbox, OneDrive, Box ni Google Drive: la versión saldría "
                           "sin esas cuentas. Usa --without-cloud si es lo que quieres, o mira docs/play-release.md.")
    return found


# --- Signature ---------------------------------------------------------------------------------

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


def signing_env(keystore_dir, env):
    """The keystore, and the SHAREON_* variables that jarsigner and keytool read to open it."""
    props_file = keystore_dir / "keystore.properties"
    props = read_properties(props_file) if props_file.is_file() else {}
    store = keystore_dir / (env.get("SHAREON_STORE_FILE") or props.get("storeFile") or "shareon-upload.jks")
    if not store.is_file():
        raise ReleaseError(f"No está el almacén de firma {store.name} en la carpeta de --keystore-dir.")
    out = {"SHAREON_KEY_ALIAS": env.get("SHAREON_KEY_ALIAS") or props.get("keyAlias") or "shareon"}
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


def sign(java, store, signing, unsigned, signed):
    # The passwords go in variables, never as arguments. The keystore is not copied.
    env = {k: v for k, v in os.environ.items() if k != KEY_ENV}
    run([java / "bin/jarsigner", "-keystore", store, "-storepass:env", "SHAREON_STORE_PASSWORD",
         "-keypass:env", "SHAREON_KEY_PASSWORD", "-sigalg", "SHA256withRSA", "-digestalg", "SHA-256",
         "-signedjar", signed, unsigned, signing["SHAREON_KEY_ALIAS"]], env={**env, **signing}, what="La firma")
    return signed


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
    """Adds a version to a track. In production, below 100 % it starts as a staged rollout."""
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
        completed = [r for r in releases if r["status"] == "completed"]
        if not completed:
            raise ReleaseError("Producción no tiene una versión completa sobre la que escalonar.")
        if percent < 100:
            new.update(status="inProgress", userFraction=fraction(percent))
            # The users outside the rollout stay on the completed release, so it has to stay in the track.
            keep += completed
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

    def release_summaries(self, track):
        # Read-only endpoint, outside edits. Does not invalidate an open edit.
        track_path = urllib.parse.quote(track, safe="")
        url = f"{API}/androidpublisher/v3/applications/{PACKAGE}/tracks/{track_path}/releases"
        reply = self.send("GET", url, None, dict(self.auth))
        releases = reply.get("releases") if isinstance(reply, dict) else None
        if not isinstance(releases, list):
            raise ReleaseError("Google Play no devolvió un estado de revisión verificable.")
        return releases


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
    """Fails before the download when Play would reject the version."""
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
        store, signing = signing_env(keystore_dir(args), env)
        return f"{store.name}, huella {min(store_fingerprint(find_java(env), store, signing))[:23]}…"

    def build_ok():
        sha = check_commit(args.repo)
        _, cloud = build_info(sha, find_build(sha, (args.repo / CONFIG).read_text(encoding="utf-8")))
        return f"en verde. Cuentas en la nube: {', '.join(cloud) or 'ninguna (hace falta --without-cloud)'}"

    def play_ok():
        with Edit(connect(args)) as edit:
            return f"{len(edit.tracks())} canales, última versión {max(edit.version_codes(), default='ninguna')}"

    steps = (("Commit y CI", lambda: check_commit(args.repo)[:SHA_IN_NAME]), ("JDK 17", lambda: "instalado" if find_java(env) else ""),
             ("Compilación en CircleCI", build_ok), ("Firma", signing_ok),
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


LIFECYCLE = frozenset(("DRAFT", "NOT_SENT_FOR_REVIEW", "IN_REVIEW", "APPROVED_NOT_PUBLISHED",
                       "NOT_APPROVED", "PUBLISHED"))
LIFECYCLE_PREFIX = "RELEASE_LIFECYCLE_STATE_"


def lifecycle_of(releases, track, version_code):
    matches = []
    for r in releases:
        if not isinstance(r, dict) or r.get("track") != track:
            raise ReleaseError("Google Play devolvió una publicación de pista inesperada.")
        artifacts = r.get("activeArtifacts", [])
        if not isinstance(artifacts, list) or any(not isinstance(a, dict) or
                type(a.get("versionCode")) is not int or not 1 <= a["versionCode"] <= 2100000000 for a in artifacts):
            raise ReleaseError("Google Play no devolvió códigos de versión verificables.")
        if any(a["versionCode"] == version_code for a in artifacts):
            state = r.get("releaseLifecycleState")
            if not isinstance(state, str) or not state.startswith(LIFECYCLE_PREFIX) or state[len(LIFECYCLE_PREFIX):] not in LIFECYCLE:
                raise ReleaseError("El estado de Google Play para este código es desconocido.")
            matches.append(state[len(LIFECYCLE_PREFIX):])
    if len(matches) != 1:
        raise ReleaseError("Google Play no identifica inequívocamente este código en esta pista.")
    return matches[0]


def cmd_review_status(args):
    if not 1 <= args.version_code <= 2100000000:
        raise ReleaseError("versionCode está fuera del rango de Google Play.")
    state = lifecycle_of(connect(args).release_summaries(args.track), args.track, args.version_code)
    say(f"{args.track}  {args.version_code}  {state}")
    if args.require_published and state != "PUBLISHED":
        raise ReleaseError("Google Play no confirma que esta versión esté publicada.")


def cmd_build(args):
    """Pushes the tag that starts the release build. It spends CircleCI credits, so it is always by hand."""
    sha = check_commit(args.repo)
    run(["gh", "api", "--method", "POST", f"repos/{GITHUB_REPO}/git/refs", "-f", f"ref=refs/tags/{build_tag(sha)}", "-f", f"sha={sha}"],
        what=f"La creación de la etiqueta {build_tag(sha)}")
    say(f"CircleCI está compilando {sha[:SHA_IN_NAME]}. «check» dice cuándo está lista: https://app.circleci.com/pipelines/github/{GITHUB_REPO}")


def cmd_publish(args):
    sha = check_commit(args.repo)
    with tempfile.TemporaryDirectory(prefix="shareon-play-") as folder:
        publish_commit(args, sha, clean_clone(args.repo, sha, folder), Path(folder))


def publish_commit(args, sha, project, folder):
    """Signs and publishes the CircleCI bundle. The version, notes and configuration come from the clean clone."""
    env = os.environ
    code, version = app_version(project)
    notes = release_notes(project)
    files = find_build(sha, (project / CONFIG).read_text(encoding="utf-8"))
    digest, cloud = build_info(sha, files)
    check_cloud(cloud, args.without_cloud)
    java = find_java(env)
    store, signing = signing_env(keystore_dir(args), env)
    expected = store_fingerprint(java, store, signing)
    if not args.sign_only:
        with Edit(connect(args)) as edit:
            check_new_version(edit, args.track, code, args.rollout)
    name = f"{version} ({code}) {sha[:SHA_IN_NAME]}"
    say(f"Versión {name} → {args.track}. Cuentas en la nube: {', '.join(cloud) or 'ninguna'}")
    for n in notes:
        say(f"Notas {n['language']}: {n['text']}")

    aab = sign(java, store, signing, download_bundle(sha, files, digest, folder), folder / Path(AAB).name)
    check_signature(java, aab, expected)
    if args.sign_only:
        (args.repo / AAB).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(aab, args.repo / AAB)
        say(f"Bundle firmado en {AAB}. No se ha subido nada.")
        return
    if check_commit(args.repo) != sha:  # android may have moved meanwhile
        raise ReleaseError("El commit ha cambiado mientras se preparaba la versión.")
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
    automatic = args.expected_commit is not None or args.expected_version_code is not None
    if automatic and (args.source != "internal" or args.track != PRODUCTION or args.rollout != 100 or
            not re.fullmatch(r"[0-9a-f]{40}", args.expected_commit or "") or
            not 8 <= (args.expected_version_code or 0) <= 2100000000):
        raise ReleaseError("La promoción automática requiere internas, producción al 100 %, commit exacto y versionCode posterior a 7.")
    if not automatic and args.rollout == 100:
        raise ReleaseError("Pasar al 100 % de una vez exige --expected-commit y --expected-version-code.")
    api = connect(args)
    with Edit(api) as edit:
        done = [r for r in edit.releases(args.source) if r["status"] == "completed"]
        if len(done) != 1 or len(done[0].get("versionCodes", [])) != 1:
            raise ReleaseError(f"El canal {args.source} no tiene una única versión completa que pasar.")
        release = done[0]
        sha = commit_of(release)
        code = int(release["versionCodes"][0])
        if automatic and (code != args.expected_version_code or sha != args.expected_commit):
            raise ReleaseError("La versión en internas no coincide con el código y commit aprobados.")
        check_ci(sha)
        target = edit.releases(args.track)
        if automatic:
            if any(r["status"] != "completed" for r in target):
                raise ReleaseError("Producción tiene un borrador, un despliegue activo o uno detenido: no se modifica.")
            if lifecycle_of(api.release_summaries("internal"), "internal", code) != "PUBLISHED":
                raise ReleaseError("Google Play no confirma la publicación de ese candidato en internas.")
        edit.set_track(args.track, plan_release(args.track, target, code, release["name"], release.get("releaseNotes", []), args.rollout))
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
    p = argparse.ArgumentParser(description="Firma el ShareOn que compila CircleCI y lo publica en Google Play.")
    p.add_argument("--key", default=os.environ.get(KEY_ENV), help=f"llave JSON de la cuenta de servicio (o {KEY_ENV})")
    p.add_argument("--repo", type=lambda s: Path(s).expanduser().resolve(), default=Path(__file__).resolve().parent.parent,
                   help="clon del repositorio (por defecto, el de este script)")
    p.add_argument("--keystore-dir", default=os.environ.get(KEYSTORE_ENV),
                   help=f"carpeta con el almacén y keystore.properties (o {KEYSTORE_ENV}; por defecto, keystore/ del clon)")
    sub = p.add_subparsers(dest="command", required=True)
    sub.add_parser("check", help="dice qué falta en este Mac, sin publicar nada").set_defaults(run=cmd_check)
    sub.add_parser("status", help="muestra las versiones de cada canal").set_defaults(run=cmd_status)

    s = sub.add_parser("review-status", help="consulta revisión y publicación sin abrir una edición")
    s.add_argument("--track", required=True, choices=("internal", "production"))
    s.add_argument("--version-code", required=True, type=int)
    s.add_argument("--require-published", action="store_true", help="falla si Play no confirma PUBLISHED")
    s.set_defaults(run=cmd_review_status)

    sub.add_parser("build", help="lanza en CircleCI la compilación de la cabeza de android").set_defaults(run=cmd_build)

    s = sub.add_parser("publish", help="descarga, firma y sube la compilación de la cabeza de android")
    s.add_argument("--track", default="internal", help="internal (por defecto), alpha, beta, production u otro canal")
    s.add_argument("--rollout", type=percentage(False), help="porcentaje inicial; obligatorio en producción")
    s.add_argument("--without-cloud", action="store_true", help="acepta una versión sin claves de Dropbox, OneDrive, Box ni Google Drive")
    s.add_argument("--sign-only", action="store_true", help="descarga, firma y comprueba la firma, sin subir nada")
    s.set_defaults(run=cmd_publish)

    s = sub.add_parser("promote", help="pasa a otro canal una versión ya subida con este script")
    s.add_argument("--from", dest="source", default="internal", help="canal de origen (por defecto internal)")
    s.add_argument("--track", required=True, help="canal de destino")
    s.add_argument("--rollout", type=percentage(True), help="porcentaje inicial; obligatorio en producción. 100 solo con las dos opciones --expected-*")
    s.add_argument("--expected-commit", help="commit completo aprobado; activa las guardas de promoción automática")
    s.add_argument("--expected-version-code", type=int, help="versionCode aprobado en las pruebas internas")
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
                and not getattr(args, "sign_only", False):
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
