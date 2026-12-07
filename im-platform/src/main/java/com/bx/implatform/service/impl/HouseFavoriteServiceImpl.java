package com.bx.implatform.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.implatform.entity.House;
import com.bx.implatform.entity.HouseFavorite;
import com.bx.implatform.entity.HouseViewHistory;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.HouseFavoriteMapper;
import com.bx.implatform.mapper.HouseViewHistoryMapper;
import com.bx.implatform.service.HouseFavoriteService;
import com.bx.implatform.service.HouseService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.vo.HouseVO;
import com.bx.implatform.vo.PageVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class HouseFavoriteServiceImpl extends ServiceImpl<HouseFavoriteMapper, HouseFavorite>
    implements HouseFavoriteService {

    private final HouseService houseService;
    private final HouseViewHistoryMapper houseViewHistoryMapper;

    @Override
    public void favorite(Long houseId) {
        Long userId = SessionContext.getSession().getUserId();
        House house = houseService.getById(houseId);
        if (Objects.isNull(house) || house.getDeleted()) {
            throw new GlobalException("房源不存在");
        }
        HouseFavorite favorite = new HouseFavorite();
        favorite.setUserId(userId);
        favorite.setHouseId(houseId);
        favorite.setCreatedTime(new Date());
        try {
            this.save(favorite);
        } catch (DuplicateKeyException e) {
            // 已收藏,幂等处理
        }
    }

    @Override
    public void unfavorite(Long houseId) {
        Long userId = SessionContext.getSession().getUserId();
        LambdaQueryWrapper<HouseFavorite> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(HouseFavorite::getUserId, userId);
        wrapper.eq(HouseFavorite::getHouseId, houseId);
        this.remove(wrapper);
    }

    @Override
    public PageVO<HouseVO> findFavorites(Long pageNo, Long pageSize) {
        Long userId = SessionContext.getSession().getUserId();
        LambdaQueryWrapper<HouseFavorite> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(HouseFavorite::getUserId, userId);
        wrapper.orderByDesc(HouseFavorite::getId);
        Page<HouseFavorite> page = this.page(new Page<>(pageNo, pageSize), wrapper);
        List<Long> houseIds = page.getRecords().stream().map(HouseFavorite::getHouseId).collect(Collectors.toList());
        return new PageVO<>(page.getTotal(), loadHouses(houseIds));
    }

    @Override
    public PageVO<HouseVO> findHistory(Long pageNo, Long pageSize) {
        Long userId = SessionContext.getSession().getUserId();
        LambdaQueryWrapper<HouseViewHistory> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(HouseViewHistory::getUserId, userId);
        wrapper.orderByDesc(HouseViewHistory::getViewTime);
        Page<HouseViewHistory> page = houseViewHistoryMapper.selectPage(new Page<>(pageNo, pageSize), wrapper);
        List<Long> houseIds = page.getRecords().stream().map(HouseViewHistory::getHouseId).collect(Collectors.toList());
        return new PageVO<>(page.getTotal(), loadHouses(houseIds));
    }

    @Override
    public void clearHistory() {
        Long userId = SessionContext.getSession().getUserId();
        LambdaQueryWrapper<HouseViewHistory> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(HouseViewHistory::getUserId, userId);
        houseViewHistoryMapper.delete(wrapper);
    }

    /**
     * 按传入顺序加载房源,已删除的房源不返回;已下架的照常返回,由前端根据状态提示
     */
    private List<HouseVO> loadHouses(List<Long> houseIds) {
        if (houseIds.isEmpty()) {
            return new ArrayList<>();
        }
        Map<Long, House> houseMap = houseService.listByIds(houseIds).stream().filter(h -> !h.getDeleted())
            .collect(Collectors.toMap(House::getId, Function.identity()));
        List<House> houses = houseIds.stream().map(houseMap::get).filter(Objects::nonNull).collect(Collectors.toList());
        return houseService.buildVOs(houses);
    }
}
