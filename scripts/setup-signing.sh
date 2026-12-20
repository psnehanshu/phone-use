#!/usr/bin/env bash
# One-time: create a permanent APK signing key and give it to GitHub Actions,
# so every release APK can update the previous one in place.
# Needs: keytool (any JDK), openssl, gh (logged in). Run from anywhere.
set -euo pipefail
REPO="${1:-psnehanshu/phone-use}"
DIR="$HOME/.phone-use-signing"
KS="$DIR/phone-use-release.jks"
mkdir -p "$DIR" && chmod 700 "$DIR"

if [ -f "$KS" ]; then
  echo "Using existing key $KS"
  PW="$(cat "$DIR/password.txt")"
else
  PW="$(openssl rand -hex 16)"
  keytool -genkeypair -keystore "$KS" -alias phone-use -keyalg RSA -keysize 4096 \
    -validity 36500 -storepass "$PW" -keypass "$PW" -dname "CN=Phone Use" >/dev/null
  echo "$PW" > "$DIR/password.txt" && chmod 600 "$DIR/password.txt" "$KS"
  echo "Created $KS"
fi

base64 < "$KS" | tr -d '\n' | gh secret set SIGNING_KEYSTORE_B64 -R "$REPO"
gh secret set SIGNING_PASSWORD -R "$REPO" --body "$PW"
echo "Secrets set on $REPO. Back up $DIR: if you lose it, future updates need an uninstall."
