# DiscForge OS

Debian 13 (Trixie) amd64 live system for audio CD burning, with a local web interface and Android remote app.

## Project source

The original project bundle is `DiscForge-OS-1_3.zip`. Add that archive to the repository root to make the included GitHub Actions ISO workflow buildable. The archive contains the live-build configuration, DiscForge web server and UI, systemd services, installer and power helpers, Android remote app and APK, and server tests.

## Build the ISO on GitHub

After the project archive and `.github/workflows/build-iso.yml` are present at the repository root:

1. Open the **Actions** tab.
2. Select **Build DiscForge ISO**.
3. Choose **Run workflow** on the `main` branch.
4. When the run completes, download the `discforge-iso` artifact.

## Pairing token

To use a stable private pairing token, add a repository Actions secret named `DISCFORGE_TOKEN`. Do not commit `token.txt` or `config/includes.chroot/etc/discforge/pairing.token`.
