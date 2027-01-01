# Changelog

What changes for users and IT admins in each version. Format: [Keep a Changelog](https://keepachangelog.com/en/1.1.0/). Versions follow `versionName` in `app/build.gradle.kts`.

## Unreleased

### Changed
- The app is now written "ShareOn", with a capital O, on the launcher, on every screen and on the page that ends a cloud sign-in. IT admins: nothing to change; the package, the managed configuration keys and the audit events, including the CEF vendor and product, stay the same.

### Fixed
- When a WebDAV, SFTP, FTPS, FTP or S3 connection fails, for example after an upload is cut, the message no longer talks about SMB and port 445: it says what to check before trying again. SMB keeps its own help.
- "Privacy policy" in the ⋮ menu now opens the current policy on the ShareOn website instead of an old page.
- When you set up a folder sync, the repeat option now states its real conditions: every 6 hours if the network is unmetered and the battery is not low. It used to say "on Wi-Fi". When it runs has not changed.

## 1.4.0

versionCode 7.

### Added
- Select several files to download or delete them at once: long press a row to mark it, then tap others. Downloads ask for one phone folder and never overwrite a file; deleting asks for one confirmation with the number of files and folders; if something fails or you cancel, a summary says what. Cancel removes the file being saved; a folder already being deleted can only be stopped on FTP, and elsewhere the app says so and offers to keep the rest. IT admins: `allow_export`, `allow_delete` and read-only connections apply to each file, and each file has its own audit event.

### Changed
- Redesigned connection list: each connection now highlights its folder.
- The ⋮ menu is now on folders too. It replaces the long press as the way to open the actions of one file or folder.

### Fixed
- In landscape with three-button navigation, the system bar no longer covers the menu of each file or the add button inside a folder.
- S3: when the region of a connection is wrong, ShareOn now says so, and names the correct region if the server gives it, instead of reporting a missing folder or a wrong password. "Test connection" and Diagnostics show the same message. The app never changes the region by itself.

## 1.3.1

versionCode 6.

### Fixed
- Opening a folder or going back now shows that folder's list. In 1.3.0 the previous list could stay on screen while taps acted on the new one.

## 1.3.0

versionCode 5.

### Added
- Open the newly saved document from the download confirmation when export is allowed.
- Filter a folder by file type from the Sort menu: PDF, images, documents, spreadsheets, video or audio. The filter works with search, keeps folders visible, survives rotation in the current folder and can be cleared from its chip or the empty state.

### Fixed
- Synchronization preserves a local edit when the remote copy also changed or there is no verified common baseline. Review the conflict before choosing a version.
- FTP and FTPS transfers report incomplete results instead of showing success. Downloads to the device are verified before ShareOn confirms that the copy was saved.
- ShareOn handles errors from managed app feedback without closing on startup on Android 8.
- Text previews decode valid UTF-8 strictly and fall back to Windows-1252, so files saved on Windows show accented characters correctly. A UTF-8 BOM is hidden and a preview truncated at 512 KB no longer ends with a broken partial character.
- Creating a folder or renaming now flags an invalid name inside the dialog, keeps the typed text and prevents the invalid operation from reaching the server.
- IT admins: a managed connection rejected by the policy (`allowed_protocols`, `require_sftp_host_key` without a valid fingerprint, or `allow_insecure_connections` false with an unencrypted protocol) now stays listed but blocked, with the policy's reason. A saved local edit with the same id no longer takes its place as the user's own connection, and its sync jobs stop with that reason. The saved edit is kept on the device and applies again once the policy allows the entry. Two side effects: a password typed for that edit is forgotten on the next `config_version` change, as for any managed connection, and the `connections=` count in the audit trail now includes blocked managed entries.
- IT admins: temporary failures reading managed settings preserve the last applied policy and SIEM configuration. If the retained policy blocks an export during a read failure, the audit trail omits document identifiers. After a failed read on startup, pending audit events are held until the app can check the policy and are recovered only for the same verified SIEM configuration.

### Changed
- IT admins: SFTP `host_key` only accepts OpenSSH `SHA256:…` fingerprints. An MD5 fingerprint (`MD5:aa:bb:…` or bare `aa:bb:…`) is now a configuration error, with or without `require_sftp_host_key`: the managed connection stays listed but blocked (a saved local edit does not replace it, even with `lock_connections` false), with a `config_warnings` entry, and the app does not connect (it never falls back to trust-on-first-use). **Installations that pin with MD5 stop connecting until the pin is replaced** with the SHA-256 fingerprint of the same host key: run `ssh-keyscan host > keys.txt`, find the line whose `ssh-keygen -l -E md5 -f keys.txt` matches the current pin, and copy the `SHA256:…` of that same line from `ssh-keygen -l -E sha256 -f keys.txt`. The app checks the key it negotiates (Ed25519 when the server offers one), so a fingerprint of another key type is refused. Without the old pin or a match, confirm the SHA-256 fingerprint through a trusted channel with the server admin (see README).

### Security
- WebDAV with HTTP Digest prefers a compatible SHA-256 challenge over MD5. When MD5 ends up being used, it still works and "Test connection" shows a warning (without credentials, address or user name). Challenges the app cannot answer correctly (unsupported algorithms such as SHA-512-256, `qop` without `auth`, or `-sess` without `qop`) are skipped instead of being signed as MD5, several challenges in one `WWW-Authenticate` header are told apart, a Digest offer the app cannot answer no longer falls back to Basic, a stale-nonce refresh is answered before a fresh stronger challenge, and a `-sess` challenge keeps one client nonce for all its requests.
- SFTP key exchange: sshj 0.40.0 offers no post-quantum hybrid (`mlkem768x25519-sha256`, `sntrup761x25519-sha512`), so `curve25519-sha256` stays first; a regression test pins the order and flags a sshj upgrade that adds one. HTTPS keeps the platform's default TLS groups.
- SFTP uses sshj 0.40, which verifies Ed25519 host-key signatures with BouncyCastle instead of the unmaintained `net.i2p.crypto:eddsa` library (CVE-2020-36843). Pinned host-key fingerprints are not affected.

## 1.2.0

versionCode 4. versionCode 3 is already taken in Google Play by 1.1.1 (inactive).

### Added
- A visible ⋮ button on every file row that opens the actions sheet.

### Fixed
- An image or PDF that cannot be previewed now offers "Open with…" instead of a spinner that never ends or a wrong company-policy notice.
- More stable when opening a damaged PDF.
- After "Download to device", the download notice shows the file name confirmed by the document provider, or a generic success message if the provider does not report one.
- IT admins: a managed yes/no setting with an unrecognised value still falls back to its safe default, and now also raises a `config_warnings` error to the MDM naming the key and the value applied, never the value received.

## 1.1.0

Version of the code when this repository was created on 2026-11-30. Earlier history is not in this repository.
