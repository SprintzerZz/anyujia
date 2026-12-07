package com.bx.implatform.service.impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.implatform.dto.LandlordApplyDTO;
import com.bx.implatform.dto.ReviewDTO;
import com.bx.implatform.entity.LandlordApply;
import com.bx.implatform.entity.User;
import com.bx.implatform.enums.NotificationType;
import com.bx.implatform.enums.ReviewStatus;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.LandlordApplyMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.service.LandlordApplyService;
import com.bx.implatform.service.NotificationService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.BeanUtils;
import com.bx.implatform.util.RentRoleChecker;
import com.bx.implatform.vo.LandlordApplyVO;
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
public class LandlordApplyServiceImpl extends ServiceImpl<LandlordApplyMapper, LandlordApply>
    implements LandlordApplyService {

    private final UserMapper userMapper;
    private final RentRoleChecker roleChecker;
    private final NotificationService notificationService;

    @Override
    public void apply(LandlordApplyDTO dto) {
        UserSession session = SessionContext.getSession();
        User user = userMapper.selectById(session.getUserId());
        if (Boolean.TRUE.equals(user.getIsLandlord())) {
            throw new GlobalException("您已是认证房东,无需重复申请");
        }
        LambdaQueryWrapper<LandlordApply> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(LandlordApply::getUserId, session.getUserId());
        wrapper.eq(LandlordApply::getStatus, ReviewStatus.PENDING.code());
        if (this.exists(wrapper)) {
            throw new GlobalException("您的申请正在审核中,请耐心等待");
        }
        LandlordApply apply = BeanUtils.copyProperties(dto, LandlordApply.class);
        apply.setUserId(session.getUserId());
        apply.setIdCardNo(dto.getIdCardNo().toUpperCase());
        apply.setStatus(ReviewStatus.PENDING.code());
        apply.setCreatedTime(new Date());
        this.save(apply);
        log.info("提交房东认证申请,用户id:{},申请id:{}", session.getUserId(), apply.getId());
    }

    @Override
    public LandlordApplyVO findMyApply() {
        UserSession session = SessionContext.getSession();
        LambdaQueryWrapper<LandlordApply> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(LandlordApply::getUserId, session.getUserId());
        wrapper.orderByDesc(LandlordApply::getId);
        wrapper.last("limit 1");
        LandlordApply apply = this.getOne(wrapper);
        if (Objects.isNull(apply)) {
            return null;
        }
        LandlordApplyVO vo = BeanUtils.copyProperties(apply, LandlordApplyVO.class);
        vo.setNickName(session.getNickName());
        vo.setPhone(mask(apply.getPhone(), 3, 4));
        vo.setIdCardNo(mask(apply.getIdCardNo(), 4, 4));
        return vo;
    }

    @Override
    public PageVO<LandlordApplyVO> findApplies(Integer status, Long pageNo, Long pageSize) {
        roleChecker.requireAdmin(SessionContext.getSession().getUserId());
        LambdaQueryWrapper<LandlordApply> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(!Objects.isNull(status), LandlordApply::getStatus, status);
        wrapper.orderByDesc(LandlordApply::getId);
        Page<LandlordApply> page = this.page(new Page<>(pageNo, pageSize), wrapper);
        Set<Long> userIds = page.getRecords().stream().map(LandlordApply::getUserId).collect(Collectors.toSet());
        Map<Long, User> userMap = userIds.isEmpty() ? Collections.emptyMap() :
            userMapper.selectBatchIds(userIds).stream().collect(Collectors.toMap(User::getId, Function.identity()));
        List<LandlordApplyVO> vos = page.getRecords().stream().map(apply -> {
            LandlordApplyVO vo = BeanUtils.copyProperties(apply, LandlordApplyVO.class);
            User user = userMap.get(apply.getUserId());
            vo.setNickName(Objects.isNull(user) ? "" : user.getNickName());
            // 管理员需要电话联系申请人核实,只脱敏身份证号
            vo.setIdCardNo(mask(apply.getIdCardNo(), 4, 4));
            return vo;
        }).collect(Collectors.toList());
        return new PageVO<>(page.getTotal(), vos);
    }

    @Transactional(rollbackFor = Exception.class)
    @Override
    public void review(ReviewDTO dto) {
        UserSession session = SessionContext.getSession();
        roleChecker.requireAdmin(session.getUserId());
        if (!dto.getApproved() && StrUtil.isBlank(dto.getReason())) {
            throw new GlobalException("请填写驳回原因");
        }
        LandlordApply apply = this.getById(dto.getId());
        if (Objects.isNull(apply)) {
            throw new GlobalException("申请不存在");
        }
        Integer status = dto.getApproved() ? ReviewStatus.APPROVED.code() : ReviewStatus.REJECTED.code();
        // 条件更新防止两个管理员同时审核同一条申请
        LambdaUpdateWrapper<LandlordApply> wrapper = Wrappers.lambdaUpdate();
        wrapper.eq(LandlordApply::getId, apply.getId());
        wrapper.eq(LandlordApply::getStatus, ReviewStatus.PENDING.code());
        wrapper.set(LandlordApply::getStatus, status);
        wrapper.set(LandlordApply::getRejectReason, dto.getApproved() ? "" : dto.getReason());
        wrapper.set(LandlordApply::getReviewerId, session.getUserId());
        wrapper.set(LandlordApply::getReviewTime, new Date());
        if (!this.update(wrapper)) {
            throw new GlobalException("该申请已被审核");
        }
        if (dto.getApproved()) {
            LambdaUpdateWrapper<User> userWrapper = Wrappers.lambdaUpdate();
            userWrapper.eq(User::getId, apply.getUserId());
            userWrapper.set(User::getIsLandlord, true);
            userMapper.update(null, userWrapper);
        }
        notificationService.notify(apply.getUserId(), NotificationType.LANDLORD_APPLY,
            dto.getApproved() ? "房东认证已通过" : "房东认证未通过",
            dto.getApproved() ? "恭喜您成为认证房东,现在可以发布房源了" : "您的房东认证申请未通过,原因:" + dto.getReason(),
            apply.getId());
        log.info("审核房东认证申请,申请id:{},审核人:{},结果:{}", apply.getId(), session.getUserId(), status);
    }

    private String mask(String value, int prefix, int suffix) {
        if (StrUtil.isEmpty(value) || value.length() <= prefix + suffix) {
            return value;
        }
        return StrUtil.hide(value, prefix, value.length() - suffix);
    }
}
