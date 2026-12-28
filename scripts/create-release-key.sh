#!/usr/bin/env bash
set -euo pipefail

# Creates the release signing key shared by all your Android apps on the host,
# outside every devbox mount, and the signing.env that scripts/build-apk.sh
# --variant release reads (other projects read the same file).
#
# Usage: scripts/create-release-key.sh
# Location: ~/.android-signing/shared/ (override with PAGEPATCH_SIGNING_DIR)

SIGNING_DIR="${PAGEPATCH_SIGNING_DIR:-$HOME/.android-signing/shared}"
KEYSTORE="${SIGNING_DIR}/release.p12"
ENV_FILE="${SIGNING_DIR}/signing.env"
ALIAS="release"

die() { echo "[ERROR] $*" >&2; exit 1; }

echo "== Checking prerequisites"
# The key must never exist inside a container: run this on the host.
if [[ -n "${DEVBOX_PROJECT:-}" || -f /.dockerenv ]]; then
    die "This runs inside a container. Run it on the host: scripts/create-release-key.sh"
fi
command -v keytool >/dev/null || die "keytool not found. It comes with the JDK (sudo apt install openjdk-17-jdk-headless)."
[[ ! -e "$KEYSTORE" ]] || die "A key already exists at ${KEYSTORE}. Delete it only if no installed app (of any project) was signed with it."

echo "== Choosing a password (at least 6 characters; you need it only if signing.env is lost)"
read -rsp "Password: " PAGEPATCH_KEYSTORE_PASS; echo
read -rsp "Repeat:   " repeat; echo
[[ "$PAGEPATCH_KEYSTORE_PASS" == "$repeat" ]] || die "The passwords differ."
(( ${#PAGEPATCH_KEYSTORE_PASS} >= 6 )) || die "keytool needs at least 6 characters."
read -rp "Name on the certificate [PagePatch]: " cn
cn="${cn:-PagePatch}"
export PAGEPATCH_KEYSTORE_PASS

echo "== Creating ${KEYSTORE}"
mkdir -p "$SIGNING_DIR"
chmod 700 "$SIGNING_DIR"
# PKCS12 keeps one password for the store and the key.
keytool -genkeypair -noprompt \
    -storetype PKCS12 \
    -keystore "$KEYSTORE" \
    -alias "$ALIAS" \
    -keyalg RSA -keysize 4096 -validity 10000 \
    -dname "CN=${cn}" \
    -storepass:env PAGEPATCH_KEYSTORE_PASS
chmod 600 "$KEYSTORE"

echo "== Writing ${ENV_FILE}"
umask 077
{
    printf 'export PAGEPATCH_KEYSTORE=%q\n' "$KEYSTORE"
    printf 'export PAGEPATCH_KEY_ALIAS=%q\n' "$ALIAS"
    printf 'export PAGEPATCH_KEYSTORE_PASS=%q\n' "$PAGEPATCH_KEYSTORE_PASS"
} > "$ENV_FILE"

KEY_INFO="$(keytool -list -keystore "$KEYSTORE" -storepass:env PAGEPATCH_KEYSTORE_PASS -alias "$ALIAS")"
grep -i "fingerprint" <<<"$KEY_INFO" || echo "$KEY_INFO"

echo
echo "Done. scripts/build-apk.sh --variant release now signs with this key."
echo "Back up ${SIGNING_DIR} (key and password) somewhere safe, off this machine:"
echo "every update of every app signed with it must be signed with this same key."
