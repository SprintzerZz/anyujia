package com.bx.implatform.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.bx.implatform.entity.HouseFavorite;
import com.bx.implatform.vo.HouseVO;
import com.bx.implatform.vo.PageVO;

public interface HouseFavoriteService extends IService<HouseFavorite> {

    /**
     * 收藏房源
     *
     * @param houseId 房源id
     */
    void favorite(Long houseId);

    /**
     * 取消收藏
     *
     * @param houseId 房源id
     */
    void unfavorite(Long houseId);

    /**
     * 我的收藏,按收藏时间倒序
     */
    PageVO<HouseVO> findFavorites(Long pageNo, Long pageSize);

    /**
     * 浏览足迹,按最近浏览时间倒序
     */
    PageVO<HouseVO> findHistory(Long pageNo, Long pageSize);

    /**
     * 清空浏览足迹
     */
    void clearHistory();
}
