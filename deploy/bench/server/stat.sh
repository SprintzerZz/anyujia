#!/bin/bash
# persistence status: staged vs persisted rows
. /opt/boxim/.env
echo "pending=$(docker exec redis redis-cli -a $REDIS_PW --no-auth-warning zcard im:message:private:pending:ids) db=$(docker exec mysql mysql -uroot -p$DB_PW -N im_platform -e 'select count(*) from im_private_message' 2>/dev/null)"
