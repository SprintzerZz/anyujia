#!/bin/bash
# usage: mon.sh <seconds> <outfile>: per-process CPU / mem + system net
D=${1:-60}; OUT=${2:-/tmp/mon.txt}
P=$(cat /opt/boxim/platform.pid); S=$(cat /opt/boxim/server.pid)
M=$(docker inspect -f '{{.State.Pid}}' mysql); R=$(docker inspect -f '{{.State.Pid}}' redis); K=$(docker inspect -f '{{.State.Pid}}' kafka)
echo "platform=$P server=$S mysql=$M redis=$R kafka=$K" > $OUT
(pidstat -u -r -h -p $P,$S,$M,$R,$K 5 $((D/5)) >> $OUT.pid) &
(sar -n DEV 5 $((D/5)) | grep -E 'eth0|IFACE' >> $OUT.net) &
(mpstat 5 $((D/5)) >> $OUT.cpu) &
wait
