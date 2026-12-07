package com.bx.implatform.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bx.implatform.entity.*;
import com.bx.implatform.enums.AppointmentStatus;
import com.bx.implatform.enums.ContractStatus;
import com.bx.implatform.enums.HouseStatus;
import com.bx.implatform.enums.ReportStatus;
import com.bx.implatform.enums.ReviewStatus;
import com.bx.implatform.mapper.*;
import com.bx.implatform.service.RentStatsService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.util.RentRoleChecker;
import com.bx.implatform.vo.RatingStatVO;
import com.bx.implatform.vo.RentStatsVO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class RentStatsServiceImpl implements RentStatsService {

    private static final int TREND_DAYS = 7;
    private static final int TOP_CITIES = 8;

    private final RentRoleChecker roleChecker;
    private final UserMapper userMapper;
    private final HouseMapper houseMapper;
    private final LandlordApplyMapper landlordApplyMapper;
    private final HouseReportMapper houseReportMapper;
    private final AppointmentMapper appointmentMapper;
    private final ContractMapper contractMapper;
    private final HouseReviewMapper houseReviewMapper;

    @Override
    public RentStatsVO stats() {
        roleChecker.requireAdmin(SessionContext.getSession().getUserId());
        RentStatsVO vo = new RentStatsVO();
        vo.setUserCount(userMapper.selectCount(null));
        vo.setLandlordCount(userMapper.selectCount(Wrappers.<User>lambdaQuery().eq(User::getIsLandlord, true)));
        vo.setHouseTotal(houseMapper.selectCount(Wrappers.<House>lambdaQuery().eq(House::getDeleted, false)));
        vo.setHouseOnline(countHouse(HouseStatus.ONLINE));
        vo.setHousePending(countHouse(HouseStatus.PENDING));
        vo.setApplyPending(landlordApplyMapper.selectCount(
            Wrappers.<LandlordApply>lambdaQuery().eq(LandlordApply::getStatus, ReviewStatus.PENDING.code())));
        vo.setReportPending(houseReportMapper.selectCount(
            Wrappers.<HouseReport>lambdaQuery().eq(HouseReport::getStatus, ReportStatus.PENDING.code())));
        vo.setAppointmentTotal(appointmentMapper.selectCount(null));
        vo.setAppointmentPending(appointmentMapper.selectCount(
            Wrappers.<Appointment>lambdaQuery().eq(Appointment::getStatus, AppointmentStatus.PENDING.code())));
        vo.setContractSigned(countContract(ContractStatus.SIGNED));
        vo.setContractPending(countContract(ContractStatus.PENDING));
        RatingStatVO rating = houseReviewMapper.statAll();
        vo.setReviewCount(rating.getCount());
        vo.setRatingAvg(rating.getAvg());
        fillTrend(vo);
        QueryWrapper<House> cityWrapper = Wrappers.query();
        cityWrapper.select("city", "count(*) as cnt");
        cityWrapper.eq("status", HouseStatus.ONLINE.code());
        cityWrapper.eq("deleted", false);
        cityWrapper.groupBy("city");
        cityWrapper.orderByDesc("cnt");
        cityWrapper.last("limit " + TOP_CITIES);
        houseMapper.selectMaps(cityWrapper).forEach(row -> {
            RentStatsVO.CityItem item = new RentStatsVO.CityItem();
            item.setCity(String.valueOf(row.get("city")));
            item.setCount(toLong(row.get("cnt")));
            vo.getTopCities().add(item);
        });
        return vo;
    }

    private Long countHouse(HouseStatus status) {
        return houseMapper.selectCount(
            Wrappers.<House>lambdaQuery().eq(House::getDeleted, false).eq(House::getStatus, status.code()));
    }

    private Long countContract(ContractStatus status) {
        return contractMapper.selectCount(Wrappers.<Contract>lambdaQuery().eq(Contract::getStatus, status.code()));
    }

    private void fillTrend(RentStatsVO vo) {
        LocalDate today = LocalDate.now();
        LocalDate from = today.minusDays(TREND_DAYS - 1);
        Map<String, Long> houses = countByDay(houseMapper, from);
        Map<String, Long> appointments = countByDay(appointmentMapper, from);
        Map<String, Long> contracts = countByDay(contractMapper, from);
        for (LocalDate d = from; !d.isAfter(today); d = d.plusDays(1)) {
            String key = d.toString();
            RentStatsVO.DailyItem item = new RentStatsVO.DailyItem();
            item.setDate(key);
            item.setHouses(houses.getOrDefault(key, 0L));
            item.setAppointments(appointments.getOrDefault(key, 0L));
            item.setContracts(contracts.getOrDefault(key, 0L));
            vo.getTrend().add(item);
        }
    }

    private <T> Map<String, Long> countByDay(BaseMapper<T> mapper, LocalDate from) {
        QueryWrapper<T> wrapper = Wrappers.query();
        wrapper.select("date(created_time) as d", "count(*) as cnt");
        wrapper.ge("created_time", from.toString());
        wrapper.groupBy("date(created_time)");
        List<Map<String, Object>> rows = mapper.selectMaps(wrapper);
        Map<String, Long> result = new HashMap<>();
        // 驱动可能把 date 映射为 java.sql.Date 或 LocalDate,两者 toString 都是 yyyy-MM-dd
        rows.forEach(row -> result.put(String.valueOf(row.get("d")), toLong(row.get("cnt"))));
        return result;
    }

    private Long toLong(Object value) {
        return value instanceof Number ? ((Number)value).longValue() : 0L;
    }
}
