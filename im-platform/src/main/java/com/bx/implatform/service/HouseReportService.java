package com.bx.implatform.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.bx.implatform.dto.HouseReportDTO;
import com.bx.implatform.dto.HouseReportHandleDTO;
import com.bx.implatform.entity.HouseReport;
import com.bx.implatform.vo.HouseReportVO;
import com.bx.implatform.vo.PageVO;

public interface HouseReportService extends IService<HouseReport> {

    /**
     * 举报房源
     */
    void submit(HouseReportDTO dto);

    /**
     * 管理员分页查询举报
     *
     * @param status 状态,为空查全部
     */
    PageVO<HouseReportVO> findForAdmin(Integer status, Long pageNo, Long pageSize);

    /**
     * 管理员处理举报。举报属实时下架房源,并一并处理该房源其他待处理的举报
     */
    void handle(HouseReportHandleDTO dto);
}
