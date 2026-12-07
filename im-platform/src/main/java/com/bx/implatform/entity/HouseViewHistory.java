package com.bx.implatform.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 房源浏览足迹
 */
@Data
@TableName("rent_house_view_history")
public class HouseViewHistory {

    @TableId
    private Long id;

    /**
     * 用户id
     */
    private Long userId;

    /**
     * 房源id
     */
    private Long houseId;

    /**
     * 最近浏览时间
     */
    private Date viewTime;

}
