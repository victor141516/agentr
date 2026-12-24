#!/system/bin/sh
# Audio or video to text with the Claude subscription signed in to Agentr. Runs in the ADB shell (Shizuku) or as root:
#     sh /data/local/tmp/transcribe FILE [-l es] [-o out.txt] [-t]
# Installed copy of tools/transcribe/transcribe.sh in Agentr's repository; see docs/transcribe.md there.
D=/data/local/tmp/agentr
export PROOT_TMP_DIR=$D/tmp
unset LD_PRELOAD

run() {
  # The session goes through a pipe: a token in the arguments or the environment would show in the process list.
  uri=$1; shift
  content read --uri "content://com.agentr.shell/claude-voice$uri" 2>&1 |
    $D/proot --kill-on-exit -0 -r $D/rootfs -b /dev -b /proc -b /sys -b /sdcard -b /storage -b /data/local/tmp -b $D/tmp:/tmp \
      -w "$PWD" /usr/bin/env HOME=/root LANG=C.UTF-8 PYTHONDONTWRITEBYTECODE=1 PATH=/usr/local/bin:/usr/bin:/bin \
      /usr/bin/python3 /root/apps/agentr/tools/transcribe/transcribe.py "$@"
}

run "" "$@"
code=$?
# 75: Claude refused the session. Renew it once.
if [ $code = 75 ]; then run "?refresh=1" "$@"; code=$?; fi
exit $code
