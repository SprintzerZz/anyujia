package com.bx.implatform.service;

import com.bx.implatform.vo.RentStatsVO;

public interface RentStatsService {

    /**
     * 管理后台统计数据,仅管理员可用
     */
    RentStatsVO stats();
}
