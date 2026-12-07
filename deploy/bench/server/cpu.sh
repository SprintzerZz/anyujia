#!/bin/bash
head -1 /tmp/mon.txt
awk '$1!="#" && NF>10 {c[$NF" "$4]+=$9; n[$NF" "$4]++} END {for (k in c) printf "%s %.0f%%\n", k, c[k]/n[k]}' /tmp/mon.txt.pid
grep Average /tmp/mon.txt.cpu
grep Average /tmp/mon.txt.net | grep eth0
