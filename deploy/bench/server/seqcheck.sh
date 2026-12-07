. /opt/boxim/.env
docker exec -i mysql mysql -uroot -p$DB_PW -N im_platform 2>/dev/null <<'SQL'
select 'private convs', count(distinct conv_key), 'rows', count(*), 'dup_seq', count(*) - (select count(*) from (select distinct conv_key, seq_no from im_private_message) t), 'null_seq', sum(seq_no is null) from im_private_message;
select 'private conv seq gaps/max mismatch', count(*) from (select conv_key, max(seq_no) m, count(*) c, min(seq_no) mi from im_private_message group by conv_key having m<>c or mi<>1) t;
select 'private order inversions', count(*) from (select conv_key, seq_no, id, lag(id) over (partition by conv_key order by seq_no) prev_id from im_private_message) t where prev_id > id;
select 'private status', status, count(*) from im_private_message group by status;
select 'groups', count(distinct group_id), 'rows', count(*), 'dup_seq', count(*) - (select count(*) from (select distinct group_id, seq_no from im_group_message) t), 'null_seq', sum(seq_no is null) from im_group_message;
select 'group seq gaps/max mismatch', count(*) from (select group_id, max(seq_no) m, count(*) c, min(seq_no) mi from im_group_message group by group_id having m<>c or mi<>1) t;
select 'group order inversions', count(*) from (select group_id, seq_no, id, lag(id) over (partition by group_id order by seq_no) prev_id from im_group_message) t where prev_id > id;
select 'group status', status, count(*) from im_group_message group by status;
SQL
