#!/bin/sh
# (Re)starts the web remote mock in the background and waits until it answers.
# Usage: sh tools/web-mock/run.sh [port] [extra server.py options]   — log in /tmp/web-mock.log
cd "$(dirname "$0")/../.." || exit 1
PORT="${1:-8099}"
[ $# -gt 0 ] && shift
PIDFILE=/tmp/web-mock.pid
[ -f "$PIDFILE" ] && kill "$(cat "$PIDFILE")" 2>/dev/null
python3 -u tools/web-mock/server.py --port "$PORT" "$@" > /tmp/web-mock.log 2>&1 &
echo $! > "$PIDFILE"
for _ in 1 2 3 4 5 6 7 8 9 10; do
  python3 -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:$PORT/mock/state', timeout=1)" 2>/dev/null && { echo "mock on :$PORT (pid $(cat $PIDFILE))"; exit 0; }
  sleep 0.3
done
echo "mock did not start:"; cat /tmp/web-mock.log; exit 1
