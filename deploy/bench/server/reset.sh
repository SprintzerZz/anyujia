#!/bin/bash
# reset message state between runs: stop apps, clear messages + redis, start apps
. /opt/boxim/.env
/opt/boxim/run.sh platform stop; /opt/boxim/run.sh server stop
docker exec mysql mysql -uroot -p$DB_PW im_platform -e "truncate im_private_message; truncate im_group_message; truncate im_private_message_archive; truncate im_group_message_archive" 2>/dev/null
docker exec redis redis-cli -a $REDIS_PW --no-auth-warning flushall
/opt/boxim/run.sh server; sleep 3; /opt/boxim/run.sh platform
for i in $(seq 60); do curl -sf localhost:8889/actuator/health >/dev/null && break; sleep 1; done
sleep 5; curl -s localhost:8889/actuator/health; echo
