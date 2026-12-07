#!/bin/bash
# usage: bench.sh <label> <boxbench args...>
cd ~/boxbench; mkdir -p logs; ulimit -n 1048576
L=$1; shift
./boxbench -label $L "$@" > logs/$L.log 2>&1
grep -E 'conn=|connect done|groups of' logs/$L.log | awk 'NR%2==1' | tail -20
tail -1 results.jsonl | jq -c '{label,conn_ok,conn_fail,send_ok,send_fail,send_qps,recv_private,recv_group,expected,loss,ack_sent,deliver_rate,push_rate,qps,connect_rate,alive_at_end,send_seconds,total_seconds,reconnect_signals,reconnect_ok,reconnect_fail,http:.http_latency,e2e:.e2e_latency,connect:.connect_latency,reconnect:.reconnect_latency,errors}'
