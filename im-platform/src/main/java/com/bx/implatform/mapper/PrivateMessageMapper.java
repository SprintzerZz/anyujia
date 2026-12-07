package com.bx.implatform.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bx.implatform.entity.PrivateMessage;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface PrivateMessageMapper extends BaseMapper<PrivateMessage> {

    @Select("SELECT MAX(seq_no) FROM im_private_message_archive WHERE conv_key = #{convKey}")
    Long selectArchivedMaxSeqNo(@Param("convKey") String convKey);

}
