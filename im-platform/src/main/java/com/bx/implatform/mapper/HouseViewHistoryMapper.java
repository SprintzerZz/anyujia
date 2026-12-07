package com.bx.implatform.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bx.implatform.entity.HouseViewHistory;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;

public interface HouseViewHistoryMapper extends BaseMapper<HouseViewHistory> {

    /**
     * 记录浏览足迹,已存在则刷新浏览时间
     */
    @Insert("insert into rent_house_view_history(user_id, house_id, view_time) values(#{userId}, #{houseId}, now()) "
        + "on duplicate key update view_time = now()")
    void upsert(@Param("userId") Long userId, @Param("houseId") Long houseId);
}
