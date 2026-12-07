package com.bx.implatform.service.impl;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.implatform.dto.HouseReportDTO;
import com.bx.implatform.dto.HouseReportHandleDTO;
import com.bx.implatform.entity.House;
import com.bx.implatform.entity.HouseReport;
import com.bx.implatform.entity.User;
import com.bx.implatform.enums.HouseStatus;
import com.bx.implatform.enums.NotificationType;
import com.bx.implatform.enums.ReportReason;
import com.bx.implatform.enums.ReportStatus;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.HouseReportMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.service.HouseReportService;
import com.bx.implatform.service.HouseService;
import com.bx.implatform.service.NotificationService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.RentRoleChecker;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.vo.HouseReportVO;
import com.bx.implatform.vo.PageVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class HouseReportServiceImpl extends ServiceImpl<HouseReportMapper, HouseReport> implements HouseReportService {

    private final HouseService houseService;
    private final NotificationService notificationService;
    private final RentRoleChecker roleChecker;
    private final SensitiveFilterUtil sensitiveFilterUtil;
    private final UserMapper userMapper;

    @Override
    public void submit(HouseReportDTO dto) {
        Long userId = SessionContext.getSession().getUserId();
        if (Objects.isNull(ReportReason.fromCode(dto.getReasonType()))) {
            throw new GlobalException("举报原因不正确");
        }
        if (ReportReason.OTHER.code().equals(dto.getReasonType()) && StrUtil.isBlank(dto.getDescription())) {
            throw new GlobalException("请填写补充说明");
        }
        House house = houseService.getById(dto.getHouseId());
        if (Objects.isNull(house) || house.getDeleted()) {
            throw new GlobalException("房源不存在");
        }
        if (house.getLandlordId().equals(userId)) {
            throw new GlobalException("不能举报自己发布的房源");
        }
        LambdaQueryWrapper<HouseReport> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(HouseReport::getHouseId, house.getId());
        wrapper.eq(HouseReport::getReporterId, userId);
        wrapper.eq(HouseReport::getStatus, ReportStatus.PENDING.code());
        if (this.exists(wrapper)) {
            throw new GlobalException("您已举报过该房源,请等待处理");
        }
        HouseReport report = new HouseReport();
        report.setHouseId(house.getId());
        report.setReporterId(userId);
        report.setLandlordId(house.getLandlordId());
        report.setReasonType(dto.getReasonType());
        report.setDescription(StrUtil.isBlank(dto.getDescription()) ? "" : sensitiveFilterUtil.filter(dto.getDescription().trim()));
        report.setImages(CollUtil.isEmpty(dto.getImages()) ? "[]" : JSON.toJSONString(dto.getImages()));
        report.setStatus(ReportStatus.PENDING.code());
        report.setHandleResult("");
        report.setCreatedTime(new Date());
        this.save(report);
        log.info("举报房源,举报人:{},房源id:{},原因:{}", userId, house.getId(), dto.getReasonType());
    }

    @Override
    public PageVO<HouseReportVO> findForAdmin(Integer status, Long pageNo, Long pageSize) {
        roleChecker.requireAdmin(SessionContext.getSession().getUserId());
        LambdaQueryWrapper<HouseReport> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(!Objects.isNull(status), HouseReport::getStatus, status);
        wrapper.orderByAsc(HouseReport::getId);
        Page<HouseReport> page = this.page(new Page<>(pageNo, pageSize), wrapper);
        return new PageVO<>(page.getTotal(), toVOs(page.getRecords()));
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public void handle(HouseReportHandleDTO dto) {
        UserSession session = SessionContext.getSession();
        roleChecker.requireAdmin(session.getUserId());
        HouseReport report = this.getById(dto.getId());
        if (Objects.isNull(report)) {
            throw new GlobalException("举报不存在");
        }
        House house = houseService.getById(report.getHouseId());
        String result = dto.getResult().trim();
        List<HouseReport> handled;
        if (dto.getOffline()) {
            LambdaQueryWrapper<HouseReport> query = Wrappers.lambdaQuery();
            query.eq(HouseReport::getHouseId, report.getHouseId());
            query.eq(HouseReport::getStatus, ReportStatus.PENDING.code());
            handled = this.list(query);
            if (handled.stream().noneMatch(r -> r.getId().equals(report.getId()))) {
                throw new GlobalException("该举报已被处理");
            }
            updateReports(handled.stream().map(HouseReport::getId).collect(Collectors.toList()), ReportStatus.OFFLINE,
                result, session.getUserId());
            if (!house.getDeleted()) {
                // 置为驳回而不是下架:房东必须修改后重新审核,不能直接重新上架
                LambdaUpdateWrapper<House> houseWrapper = Wrappers.lambdaUpdate();
                houseWrapper.eq(House::getId, house.getId());
                houseWrapper.set(House::getStatus, HouseStatus.REJECTED.code());
                houseWrapper.set(House::getRejectReason, "因被举报下架:" + result);
                houseWrapper.set(House::getUpdatedTime, new Date());
                houseService.update(houseWrapper);
                notificationService.notify(house.getLandlordId(), NotificationType.HOUSE_OFFLINE, "房源因被举报下架",
                    String.format("您的房源「%s」经核实存在问题,已被下架。说明:%s。修改后可重新提交审核", house.getTitle(), result),
                    house.getId());
            }
        } else {
            handled = List.of(report);
            if (!ReportStatus.PENDING.code().equals(report.getStatus())) {
                throw new GlobalException("该举报已被处理");
            }
            updateReports(List.of(report.getId()), ReportStatus.DISMISSED, result, session.getUserId());
        }
        for (HouseReport r : handled) {
            String content = dto.getOffline() ?
                String.format("您举报的房源「%s」经核实已下架,感谢您的反馈。说明:%s", house.getTitle(), result) :
                String.format("您举报的房源「%s」经核实暂未发现问题。说明:%s", house.getTitle(), result);
            notificationService.notify(r.getReporterId(), NotificationType.REPORT_RESULT, "举报处理结果", content, r.getId());
        }
        log.info("处理举报,举报id:{},处理人:{},下架:{}", dto.getId(), session.getUserId(), dto.getOffline());
    }

    private void updateReports(List<Long> ids, ReportStatus status, String result, Long handlerId) {
        LambdaUpdateWrapper<HouseReport> wrapper = Wrappers.lambdaUpdate();
        wrapper.in(HouseReport::getId, ids);
        wrapper.eq(HouseReport::getStatus, ReportStatus.PENDING.code());
        wrapper.set(HouseReport::getStatus, status.code());
        wrapper.set(HouseReport::getHandleResult, result);
        wrapper.set(HouseReport::getHandlerId, handlerId);
        wrapper.set(HouseReport::getHandleTime, new Date());
        if (this.baseMapper.update(null, wrapper) != ids.size()) {
            // 并发处理导致部分举报已被他人处理,整体回滚
            throw new GlobalException("举报已被其他管理员处理,请刷新");
        }
    }

    private List<HouseReportVO> toVOs(List<HouseReport> reports) {
        if (reports.isEmpty()) {
            return new ArrayList<>();
        }
        Set<Long> houseIds = reports.stream().map(HouseReport::getHouseId).collect(Collectors.toSet());
        Map<Long, House> houseMap = houseService.listByIds(houseIds).stream()
            .collect(Collectors.toMap(House::getId, Function.identity()));
        Set<Long> userIds = new HashSet<>();
        reports.forEach(r -> {
            userIds.add(r.getReporterId());
            userIds.add(r.getLandlordId());
        });
        Map<Long, User> userMap = userMapper.selectBatchIds(userIds).stream()
            .collect(Collectors.toMap(User::getId, Function.identity()));
        return reports.stream().map(r -> {
            HouseReportVO vo = new HouseReportVO();
            vo.setId(r.getId());
            vo.setHouseId(r.getHouseId());
            vo.setLandlordId(r.getLandlordId());
            vo.setReporterId(r.getReporterId());
            vo.setReasonType(r.getReasonType());
            ReportReason reason = ReportReason.fromCode(r.getReasonType());
            vo.setReasonText(Objects.isNull(reason) ? "" : reason.desc());
            vo.setDescription(r.getDescription());
            vo.setImages(StrUtil.isBlank(r.getImages()) ? new ArrayList<>() : JSON.parseArray(r.getImages(), String.class));
            vo.setStatus(r.getStatus());
            vo.setHandleResult(r.getHandleResult());
            vo.setCreatedTime(r.getCreatedTime());
            House house = houseMap.get(r.getHouseId());
            if (!Objects.isNull(house)) {
                vo.setHouseTitle(house.getTitle());
                vo.setHouseCover(house.getCoverImage());
                vo.setHouseStatus(house.getStatus());
            }
            User reporter = userMap.get(r.getReporterId());
            vo.setReporterNickName(Objects.isNull(reporter) ? "" : reporter.getNickName());
            User landlord = userMap.get(r.getLandlordId());
            vo.setLandlordNickName(Objects.isNull(landlord) ? "" : landlord.getNickName());
            return vo;
        }).collect(Collectors.toList());
    }
}
