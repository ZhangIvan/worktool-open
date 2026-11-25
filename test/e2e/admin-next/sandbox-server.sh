#!/bin/bash
# (路径按环境调整:E2E_DIR=工作目录,REPO=仓库根;BIN/UI/证书路径见脚本内)
# E2E sandbox server (production binary, production-default flags: every experimental flag OFF).
# usage: srv.sh start|stop|status   (server lives only for the duration of one bash call)
E=${E2E_DIR}; BIN=${REPO}/local-private/build/wtos-linux-amd64-e2e-csp; UI=${REPO}/admin-next/dist; PORT=8463
ARGS="-listen 127.0.0.1:$PORT -tls-cert $E/tls/e2e.crt -tls-key $E/tls/e2e.key -db $E/e2e.db -admin-ui $UI -callback-url http://127.0.0.1:8464/cb -callback-secret "${WT_CALLBACK_SECRET:?set WT_CALLBACK_SECRET (any throwaway value)}"
case "$1" in
  start)
    [ -f $E/tokens.env ] || { umask 077; $BIN $ARGS -issue-admin-token 2>>$E/server.log | grep '^ADMIN_TOKEN=' > $E/tokens.env; $BIN $ARGS -issue-approver-token 2>>$E/server.log | grep '^APPROVER_TOKEN=' >> $E/tokens.env; }
    cd $E && (setsid nohup $BIN $ARGS >> $E/server.log 2>&1 < /dev/null &) 
    for i in $(seq 1 30); do curl -skf --max-time 2 https://127.0.0.1:$PORT/healthz >/dev/null 2>&1 && break; sleep 0.3; done
    curl -sk --max-time 3 https://127.0.0.1:$PORT/readyz | grep -q '"readiness":"ready"' && echo "server ready" || { echo "server NOT ready"; tail -5 $E/server.log; }
    ;;
  stop) pkill -x "${BIN##*/}" && echo "server stopped" || echo "server not running" ;;
  status) curl -sk --max-time 3 https://127.0.0.1:$PORT/healthz; echo ;;
esac
