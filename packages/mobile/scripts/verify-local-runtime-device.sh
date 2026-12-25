#!/system/bin/sh
# One-shot on-device acceptance check for the OpenChamber local Ubuntu runtime.
#
# Run from a Root shell on the phone after installing a new APK, for example:
#   su -c 'sh /data/local/tmp/verify-local-runtime-device.sh'
# or push this file with adb and run it there.
#
# Exits 0 only when every check passes. Any failure prints FAIL with the reason.
# This script only reads state and probes loopback; it does not start or stop the server.

BB=/data/adb/ksu/bin/busybox
[ -x "$BB" ] || BB=/system/bin/busybox
[ -x "$BB" ] || BB=busybox

PKG=com.openchamber.app
PORT=43821
FAILED=0

say() { printf '%s\n' "$*"; }
pass() { say "PASS $*"; }
fail() { say "FAIL $*"; FAILED=1; }

say "== OpenChamber local runtime device verification =="

# 1. Root capability inside the chroot runtime.
NODE_PID=""
for pid in /proc/[0-9]*; do
  [ -r "$pid/cmdline" ] || continue
  cmd=$("$BB" tr '\000' ' ' < "$pid/cmdline" 2>/dev/null)
  case "$cmd" in
    *"/opt/openchamber/mobile-server.mjs"*) NODE_PID=${pid##*/} ;;
  esac
done
if [ -z "$NODE_PID" ]; then
  fail "no running /opt/openchamber/mobile-server.mjs process found (start the local server first)"
else
  pass "server process found: pid=$NODE_PID"
  uid=$("$BB" awk '/^Uid:/{print $2}' "/proc/$NODE_PID/status" 2>/dev/null)
  cap=$("$BB" awk '/^CapEff:/{print $2}' "/proc/$NODE_PID/status" 2>/dev/null)
  nnp=$("$BB" awk '/^NoNewPrivs:/{print $2}' "/proc/$NODE_PID/status" 2>/dev/null)
  [ "$uid" = "0" ] && pass "chroot uid=0" || fail "chroot uid=$uid (expected 0)"
  case "$cap" in
    ""|0000000000000000) fail "CapEff=$cap (expected non-zero root capabilities)" ;;
    *) pass "CapEff=$cap" ;;
  esac
  [ "$nnp" = "0" ] && pass "NoNewPrivs=0" || fail "NoNewPrivs=$nnp (expected 0)"
fi

# 2. Loopback health and per-launch challenge header.
HDR=$(timeout 5 curl -sS -D - -o /dev/null "http://127.0.0.1:$PORT/health" 2>/dev/null | tr -d '\r')
if printf '%s' "$HDR" | "$BB" grep -qi '^HTTP/.* 200'; then
  pass "GET /health returned 200"
else
  fail "GET /health did not return 200"
fi
if printf '%s' "$HDR" | "$BB" grep -qi '^X-OpenChamber-Runtime-Challenge:'; then
  pass "health response carries X-OpenChamber-Runtime-Challenge"
else
  fail "health response missing X-OpenChamber-Runtime-Challenge"
fi

# 3. Process-group marker must be visible and removable from the app side.
APP_UID=$("$BB" stat -c '%u' "/data/data/$PKG" 2>/dev/null)
if [ -z "$APP_UID" ]; then
  fail "cannot determine app uid for $PKG"
else
  MARKER_DIR="/data/local/tmp/openchamber-local-linux-$APP_UID"
  if [ -d "$MARKER_DIR" ]; then
    mode=$("$BB" stat -c '%a' "$MARKER_DIR" 2>/dev/null)
    owner=$("$BB" stat -c '%U:%G' "$MARKER_DIR" 2>/dev/null)
    pass "marker directory exists: $MARKER_DIR ($owner mode $mode)"
    case "$mode" in
      *1777|1777) pass "marker directory is sticky 01777" ;;
      *) fail "marker directory mode=$mode (expected 1777; app and root must both be able to remove markers)" ;;
    esac
    if [ -f "$MARKER_DIR/server.pgid" ]; then
      pass "server.pgid present: $(cat "$MARKER_DIR/server.pgid" 2>/dev/null | cut -c1-40)"
    else
      fail "server.pgid missing from $MARKER_DIR while server is running"
    fi
  else
    fail "marker directory missing: $MARKER_DIR"
  fi
fi

# 4. Post-stop state: when no server is running, the port must be free and the
#    marker must be gone (a marker left behind blocks the next start).
if [ -z "$NODE_PID" ]; then
  if "$BB" netstat -ltn 2>/dev/null | "$BB" grep -q ":$PORT "; then
    fail "port $PORT still listening while no server process is running"
  else
    pass "port $PORT is free while server is stopped"
  fi
  if [ -n "$APP_UID" ] && [ -f "/data/local/tmp/openchamber-local-linux-$APP_UID/server.pgid" ]; then
    fail "server.pgid still present after server stopped (blocks next start)"
  else
    pass "no stale server.pgid after stop"
  fi
fi

say "== result: $([ "$FAILED" = 0 ] && echo ALL_PASS || echo FAILED) =="
exit "$FAILED"
