package com.bx.implatform.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bx.implatform.entity.GroupMessage;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface GroupMessageMapper extends BaseMapper<GroupMessage> {

    @Select("SELECT MAX(seq_no) FROM im_group_message_archive WHERE group_id = #{groupId}")
    Long selectArchivedMaxSeqNo(@Param("groupId") Long groupId);

}
