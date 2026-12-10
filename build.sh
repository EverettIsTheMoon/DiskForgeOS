#!/bin/sh
# Build the DiscForge live ISO. Run on Debian 13: sudo ./build.sh
set -eu
cd "$(dirname "$0")"
if [ "$(id -u)" != 0 ]; then echo "Run with sudo: sudo ./build.sh" >&2; exit 1; fi
if ! command -v lb >/dev/null; then
  echo "Install the tools first: sudo apt install live-build debootstrap xorriso squashfs-tools" >&2; exit 1
fi
# Unzipping on some systems drops the executable bit.
chmod +x auto/config config/hooks/normal/*.hook.chroot \
  config/includes.chroot/usr/local/bin/discforge-pairing config/includes.chroot/usr/local/bin/discforge-console config/includes.chroot/usr/local/sbin/discforge-power config/includes.chroot/usr/local/sbin/discforge-install config/includes.chroot/opt/discforge/server.py
# The pairing token is created once and kept in token.txt next to this script,
# so every rebuild and every boot uses the same one. Delete token.txt to get a new one.
TOKEN_SRC=token.txt
if [ ! -s "$TOKEN_SRC" ] && [ -n "${DISCFORGE_TOKEN:-}" ]; then
  echo "$DISCFORGE_TOKEN" > "$TOKEN_SRC"   # e.g. from a GitHub secret
fi
if [ ! -s "$TOKEN_SRC" ]; then
  RAW=$(LC_ALL=C tr -dc 'ABCDEFGHJKMNPQRSTUVWXYZ23456789' </dev/urandom | head -c 12)
  echo "$RAW" | sed 's/\(....\)\(....\)\(....\)/\1-\2-\3/' > "$TOKEN_SRC"
fi
mkdir -p config/includes.chroot/etc/discforge
cp "$TOKEN_SRC" config/includes.chroot/etc/discforge/pairing.token
echo "Pairing token: $(cat "$TOKEN_SRC")"
lb clean --purge
lb config
lb build
ls -lh ./*.iso
