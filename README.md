# DiscForge OS 1.1: audio CD burning appliance

A Debian 13 (Trixie) amd64 live system that turns a PC with a CD writer into an
audio CD station, controlled from a web browser or the Android app.

## Build the ISO
On Debian 13:

    sudo apt install live-build debootstrap xorriso squashfs-tools
    sudo ./build.sh

Write the resulting `live-image-amd64.hybrid.iso` to a USB stick. It runs from the
stick and does not install itself to the PC's drive.

## First boot
1. Connect the PC to your home network (cable, or `sudo nmtui` for Wi-Fi).
2. The screen shows the address and a pairing token such as `K7QF-9MRW-3HXD`.
   Run `discforge-pairing` to show them again.
3. Open `http://PC-IP:8080` (or `http://discforge.local:8080`) in a browser, or use
   the phone app, and enter the token.

## Using it
* Add audio files, name and reorder tracks, add cover art, then save the album.
* **Test run** checks the drive and disc with the laser off (some drives do not
  support it). **Burn disc** writes the CD, then opens the tray.
* A real burn cannot be cancelled once writing starts.

## Keep albums and the token after a reboot (optional)
A live system forgets everything at shutdown unless the USB stick has a partition
labelled `persistence`. Create an ext4 partition in the stick's free space, then:

    sudo mkfs.ext4 -L persistence /dev/sdXN
    sudo mount /dev/sdXN /mnt
    echo "/var/lib/discforge" | sudo tee /mnt/persistence.conf
    sudo umount /mnt

Check the device name with `lsblk` first: formatting the wrong one destroys its data.
Without persistence, uploads live in RAM, so a PC with at least 4 GB is advisable.

## Audio and CD-Text
Tracks are converted to 16-bit, 44.1 kHz stereo and written disc-at-once with
cdrdao. Tracks shorter than 4 seconds are padded with silence (the CD minimum).
CD-Text holds Western European characters only; other characters show as `?`.
Whether CD-Text appears also depends on the writer, the disc and the player.
Cover art, year and genre are saved with the album but are not written to the disc.

## Security
Use it on a trusted home network only: the connection is plain HTTP, so do not
forward port 8080. SSH is off by default because the live user has a well-known
password. To enable it: `passwd && sudo systemctl enable --now ssh`.

## Tests
    python3 tests/test_server.py     # needs python3-flask, ffmpeg, cdrdao

The tests use a pretend CD drive; they do not replace burning a real disc.
