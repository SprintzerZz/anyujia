#!/usr/bin/env bash
# Fast SQL bulk seeding on Server B for dual-server benchmarks:
# - 200,000 users (u1..u200000, password=123456)
# - Friend ring for users 1..1000 (50 friends each -> 50,000 rows) + smoke clique 1..20
# - Groups:
#     * 10 x 100 members (groups 101..110)
#     *  2 x 500 members (groups 201..202)
#     *  3 x 1000 members (groups 301..303)
#     *  1 x 5000 members (group 501, members 1..5000)
# Outputs /opt/boxim/groups.json
set -euo pipefail

D=/opt/boxim
set -a; . "$D/.env"; set +a

echo "[seed] Generating SQL and groups.json..."
python3 - <<'PY' > /tmp/seed_boxim.sql
import json

# Valid BCrypt hash for "123456" (cost 10)
BCRYPT_123456 = "$2a$10$7JB720yubVSZvUI0rEqK/.VqGOZTH.ulu33dHOiBE8ByOhJIrdAu2"

print("SET autocommit=0;")
print("SET unique_checks=0;")
print("SET foreign_key_checks=0;")
print("TRUNCATE TABLE im_user;")
print("TRUNCATE TABLE im_friend;")
print("TRUNCATE TABLE im_group;")
print("TRUNCATE TABLE im_group_member;")
print("TRUNCATE TABLE im_private_message;")
print("TRUNCATE TABLE im_group_message;")
print("TRUNCATE TABLE im_private_message_archive;")
print("TRUNCATE TABLE im_group_message_archive;")
print("TRUNCATE TABLE im_message_deletion;")
print("TRUNCATE TABLE im_group_read_position;")

# 1. Seed 200,000 users in batches of 5000
TOTAL_USERS = 200000
BATCH = 5000
for start in range(1, TOTAL_USERS + 1, BATCH):
    end = min(TOTAL_USERS, start + BATCH - 1)
    vals = []
    for uid in range(start, end + 1):
        vals.append(f"({uid},'u{uid}','u{uid}','','','{BCRYPT_123456}',0,0,'',1,'',NOW())")
    print("INSERT INTO im_user(id,user_name,nick_name,head_image,head_image_thumb,password,sex,is_banned,reason,type,signature,created_time) VALUES " + ",".join(vals) + ";")
print("COMMIT;")

# 2. Seed friend ring for users 1..1000 (50 friends each: +/- 1..25)
RING = 1000
HALF = 25
f_rows = []
for i in range(RING):
    u = i + 1
    for k in range(1, HALF + 1):
        for target in (((i + k) % RING) + 1, ((i - k + RING) % RING) + 1):
            f_rows.append(f"({u},{target},'u{target}','',0,0,0,NOW(),1)")
    if len(f_rows) >= 5000:
        print("INSERT INTO im_friend(user_id,friend_id,friend_nick_name,friend_head_image,is_dnd,is_top,deleted,created_time,version) VALUES " + ",".join(f_rows) + ";")
        f_rows.clear()
if f_rows:
    print("INSERT INTO im_friend(user_id,friend_id,friend_nick_name,friend_head_image,is_dnd,is_top,deleted,created_time,version) VALUES " + ",".join(f_rows) + ";")
print("COMMIT;")

# 3. Seed groups & members
groups_def = []
# 10 x 100-member groups (non-overlapping 1..1000)
for idx in range(10):
    gid = 101 + idx
    members = list(range(idx * 100 + 1, (idx + 1) * 100 + 1))
    groups_def.append({"id": gid, "name": f"g100_{idx+1}", "members": members})
# 2 x 500-member groups (1..1000)
for idx in range(2):
    gid = 201 + idx
    members = list(range(idx * 500 + 1, (idx + 1) * 500 + 1))
    groups_def.append({"id": gid, "name": f"g500_{idx+1}", "members": members})
# 3 x 1000-member groups (1..3000)
for idx in range(3):
    gid = 301 + idx
    members = list(range(idx * 1000 + 1, (idx + 1) * 1000 + 1))
    groups_def.append({"id": gid, "name": f"g1000_{idx+1}", "members": members})
# 1 x 5000-member group (1..5000)
groups_def.append({"id": 501, "name": "g5000_1", "members": list(range(1, 5001))})

g_vals = [f"({g['id']},'{g['name']}',{g['members'][0]},'','','',0,'',0,NOW())" for g in groups_def]
print("INSERT INTO im_group(id,name,owner_id,head_image,head_image_thumb,notice,is_banned,reason,dissolve,created_time) VALUES " + ",".join(g_vals) + ";")

m_vals = []
for g in groups_def:
    gid = g["id"]
    for uid in g["members"]:
        # created_time 1 day ago so test messages are always visible after join
        m_vals.append(f"({gid},{uid},'u{uid}','','','',0,0,0,NULL,DATE_SUB(NOW(), INTERVAL 1 DAY),1)")
        if len(m_vals) >= 5000:
            print("INSERT INTO im_group_member(group_id,user_id,user_nick_name,remark_nick_name,head_image,remark_group_name,is_dnd,is_top,quit,quit_time,created_time,version) VALUES " + ",".join(m_vals) + ";")
            m_vals.clear()
if m_vals:
    print("INSERT INTO im_group_member(group_id,user_id,user_nick_name,remark_nick_name,head_image,remark_group_name,is_dnd,is_top,quit,quit_time,created_time,version) VALUES " + ",".join(m_vals) + ";")
print("COMMIT;")
print("SET unique_checks=1;")
print("SET foreign_key_checks=1;")
print("SET autocommit=1;")

with open("/opt/boxim/groups.json", "w", encoding="utf-8") as f:
    json.dump([{"id": g["id"], "members": g["members"]} for g in groups_def], f)
PY

echo "[seed] Loading SQL into boxim-mysql..."
sudo docker exec -i boxim-mysql mysql -uroot -p"$DB_PW" im_platform < /tmp/seed_boxim.sql
rm -f /tmp/seed_boxim.sql
sudo docker exec boxim-mysql mysql -uroot -p"$DB_PW" -N im_platform -e "
SELECT 'users', COUNT(*) FROM im_user
UNION ALL SELECT 'friends', COUNT(*) FROM im_friend
UNION ALL SELECT 'groups', COUNT(*) FROM im_group
UNION ALL SELECT 'members', COUNT(*) FROM im_group_member;"
echo "[seed] Done! groups.json written to /opt/boxim/groups.json"
