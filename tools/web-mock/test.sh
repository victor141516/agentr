#!/bin/sh
# Runs the web remote's end-to-end tests: starts the mock (:8099) and drives headless Chromium against it.
# Usage (inside Alpine): sh tools/web-mock/test.sh [e2e.py options, e.g. -k approval --shots]
# Needs: apk add chromium font-noto; the LD_PRELOAD shims of this environment (libsockfix for Chromium's sockets).
cd "$(dirname "$0")/../.." || exit 1
sh tools/web-mock/run.sh 8099 --approve-delay 0.8 || exit 1
python3 -u tools/web-mock/e2e.py "$@"
status=$?
[ -f /tmp/web-mock.pid ] && kill "$(cat /tmp/web-mock.pid)" 2>/dev/null
exit $status
