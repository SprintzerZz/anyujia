package com.bx.implatform.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.bx.implatform.dto.LandlordApplyDTO;
import com.bx.implatform.dto.ReviewDTO;
import com.bx.implatform.entity.LandlordApply;
import com.bx.implatform.vo.LandlordApplyVO;
import com.bx.implatform.vo.PageVO;

public interface LandlordApplyService extends IService<LandlordApply> {

    /**
     * 提交房东认证申请
     *
     * @param dto 申请信息
     */
    void apply(LandlordApplyDTO dto);

    /**
     * 查询当前用户最近一次申请
     *
     * @return 申请信息,未申请过返回null
     */
    LandlordApplyVO findMyApply();

    /**
     * 管理员分页查询申请
     *
     * @param status   审核状态,为空查全部
     * @param pageNo   页码
     * @param pageSize 每页条数
     * @return 申请列表
     */
    PageVO<LandlordApplyVO> findApplies(Integer status, Long pageNo, Long pageSize);

    /**
     * 管理员审核申请
     *
     * @param dto 审核结果
     */
    void review(ReviewDTO dto);
}
