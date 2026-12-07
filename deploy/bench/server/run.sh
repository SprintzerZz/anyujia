#!/bin/bash
# usage: run.sh platform|server start|stop
set -a; . /opt/boxim/.env; set +a
M=$1; A=${2:-start}; D=/opt/boxim
PIDF=$D/$M.pid
if [ "$A" = stop ]; then [ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; for i in $(seq 90); do [ -f $PIDF ] && kill -0 $(cat $PIDF) 2>/dev/null || break; sleep 1; done; [ -f $PIDF ] && kill -9 $(cat $PIDF) 2>/dev/null; rm -f $PIDF; exit 0; fi
ulimit -n 1048576
if [ $M = platform ]; then
  HEAP="${PLATFORM_HEAP:--Xms4g -Xmx4g}"
  EXTRA="--logging.config=file:$D/conf/logback-bench.xml --spring.profiles.active=bench --spring.config.additional-location=file:$D/conf/platform/ --im.rate-limit.enabled=${RATE_LIMIT:-false} --im.push.enabled=false"
else
  HEAP="${SERVER_HEAP:--Xms3g -Xmx3g}"
  EXTRA="--logging.config=file:$D/conf/logback-bench.xml --spring.profiles.active=bench --spring.config.additional-location=file:$D/conf/server/"
fi
nohup java $HEAP -XX:+UseG1GC -XX:MaxGCPauseMillis=100 -XX:+AlwaysPreTouch -Xlog:gc*:file=$D/logs/$M-gc.log:time,uptime:filecount=3,filesize=50m \
  -Duser.timezone=Asia/Shanghai -jar $D/im-$M.jar $EXTRA > $D/logs/$M.out 2>&1 &
echo $! > $PIDF
echo started $M pid $(cat $PIDF)
