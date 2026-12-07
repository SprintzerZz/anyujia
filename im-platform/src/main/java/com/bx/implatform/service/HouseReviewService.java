package com.bx.implatform.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.bx.implatform.dto.HouseReviewDTO;
import com.bx.implatform.entity.HouseReview;
import com.bx.implatform.vo.HouseReviewVO;
import com.bx.implatform.vo.PageVO;

public interface HouseReviewService extends IService<HouseReview> {

    /**
     * 租客对已签署合同的房源进行评价,每份合同只能评价一次
     *
     * @param dto 评价内容
     */
    void submit(HouseReviewDTO dto);

    /**
     * 房源的评价列表
     */
    PageVO<HouseReviewVO> findByHouse(Long houseId, Long pageNo, Long pageSize);
}
