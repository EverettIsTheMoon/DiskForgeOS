# DiscForge OS

Debian 13 (Trixie) amd64 live system for audio CD burning, with a local web interface and Android remote app.

## Build the ISO on GitHub

1. Open the **Actions** tab.
2. Select **Build DiscForge ISO**.
3. Choose **Run workflow** on the `main` branch.
4. When the run completes, download the `discforge-iso` artifact.

The build uses the project archive committed as `DiscForge-OS-1_3.zip`. The workflow extracts it and runs the included `build.sh` using Debian live-build.

## Pairing token

The build generates a pairing token if one is not supplied. To use a stable private token, add a repository Actions secret named `DISCFORGE_TOKEN`. Do not commit `token.txt` or `config/includes.chroot/etc/discforge/pairing.token`.

## Project contents

The archive includes the live-build configuration, DiscForge web server and UI, systemd services, installer and power helpers, Android remote app and APK, and server tests.

See the included project README for detailed setup and usage instructions.
