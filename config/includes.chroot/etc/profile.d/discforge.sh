# Print pairing details when someone logs in on the PC's own screen.
case "$(tty 2>/dev/null)" in
  /dev/tty1) [ -x /usr/local/bin/discforge-pairing ] && /usr/local/bin/discforge-pairing ;;
esac
