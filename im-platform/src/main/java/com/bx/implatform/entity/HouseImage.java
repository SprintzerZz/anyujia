package com.bx.implatform.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 房源图片
 */
@Data
@TableName("rent_house_image")
public class HouseImage {

    @TableId
    private Long id;

    /**
     * 房源id
     */
    private Long houseId;

    /**
     * 原图
     */
    private String url;

    /**
     * 缩略图
     */
    private String thumbUrl;

    /**
     * 排序
     */
    private Integer sort;

}
