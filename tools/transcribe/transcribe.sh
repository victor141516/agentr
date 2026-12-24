#!/system/bin/sh
# Audio or video to text with the Claude subscription signed in to Agentr. From Agentr's run_shell:
#     CLAUDE_TOKEN={{secret:CLAUDE_TOKEN}} sh /data/local/tmp/transcribe FILE [-l es] [-o out.txt] [-t]
# Installed copy of tools/transcribe/transcribe.sh in Agentr's repository; see docs/transcribe.md there.
D=/data/local/tmp/agentr
export PROOT_TMP_DIR=$D/tmp
unset LD_PRELOAD
# The token stays in the environment: as an argument it would show in the process list.
exec $D/proot --kill-on-exit -0 -r $D/rootfs -b /dev -b /proc -b /sys -b /sdcard -b /storage -b /data/local/tmp -b $D/tmp:/tmp \
  -w "$PWD" /usr/bin/env HOME=/root LANG=C.UTF-8 PYTHONDONTWRITEBYTECODE=1 PATH=/usr/local/bin:/usr/bin:/bin \
  /usr/bin/python3 /root/apps/agentr/tools/transcribe/transcribe.py "$@"
