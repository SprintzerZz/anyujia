package com.bx.implatform.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.bx.implatform.entity.HouseReview;
import com.bx.implatform.vo.RatingStatVO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface HouseReviewMapper extends BaseMapper<HouseReview> {

    @Select("select count(*) as count, ifnull(round(avg(rating), 1), 0) as avg from rent_house_review where house_id = #{houseId}")
    RatingStatVO statByHouse(@Param("houseId") Long houseId);

    @Select("select count(*) as count, ifnull(round(avg(rating), 1), 0) as avg from rent_house_review where landlord_id = #{landlordId}")
    RatingStatVO statByLandlord(@Param("landlordId") Long landlordId);

    @Select("select count(*) as count, ifnull(round(avg(rating), 1), 0) as avg from rent_house_review")
    RatingStatVO statAll();
}
