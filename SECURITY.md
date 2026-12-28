# Security

## Report a vulnerability

Do not post the details in an issue. Use **Security → Report a vulnerability** on this repository. If that option is not shown, use the [help form](https://shareon.securecontacts.app/en/help): choose "Other question" and start the message with "Security". A maintainer will contact you privately at the email address you give. We reply as soon as possible.

Please include the app version, the Android version, the protocol and server software involved (without real host names or credentials) and the steps to reproduce.

## Supported versions

Only the latest version on the `android` branch receives fixes.

## Secrets in this repository

No keystore, password or OAuth client value belongs in Git. `.gitignore` excludes `keystore/`, `oauth.properties` and `local.properties`, and every pull request is scanned for secrets in CI.
