#!/bin/sh
# Stand-in drive for the tests. The disc layout is still checked by the real cdrdao.
REAL=${REAL_CDRDAO:-/usr/bin/cdrdao}
MODE=$(cat "$FAKE_STATE" 2>/dev/null || echo blank)
case "$1" in
  disk-info)
    [ "$MODE" = nodisc ] && { echo "ERROR: Unit not ready."; exit 1; }
    EMPTY=yes; [ "$MODE" = used ] && EMPTY=no
    printf 'CD-RW                : no\nTotal Capacity       : 79:57:73 (359848 blocks, 702 MB)\nCD-R empty           : %s\n' "$EMPTY" ;;
  write|simulate)
    for last; do :; done
    "$REAL" show-toc "$last" > "$FAKE_STATE.shown" 2>&1 || { cat "$FAKE_STATE.shown"; exit 1; }
    "$REAL" read-test "$last" || exit 1
    cp "$last" "$FAKE_STATE.toc"
    echo "$@" > "$FAKE_STATE.args"
    [ "$MODE" = writefail ] && { echo "ERROR: Write data failed."; exit 1; }
    for i in 1 2 3 4; do printf 'Writing track %02d (mode AUDIO/AUDIO )...\n' $i; printf 'Wrote %s of 4 MB (Buffers 100%%  98%%).\r' $i; sleep ${FAKE_DELAY:-0.3}; done
    echo "Writing finished successfully." ;;
esac
