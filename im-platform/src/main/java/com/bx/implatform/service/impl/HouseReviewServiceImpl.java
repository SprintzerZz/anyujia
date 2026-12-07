package com.bx.implatform.service.impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.implatform.dto.HouseReviewDTO;
import com.bx.implatform.entity.Contract;
import com.bx.implatform.entity.House;
import com.bx.implatform.entity.HouseReview;
import com.bx.implatform.entity.User;
import com.bx.implatform.enums.ContractStatus;
import com.bx.implatform.enums.NotificationType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.ContractMapper;
import com.bx.implatform.mapper.HouseReviewMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.service.HouseReviewService;
import com.bx.implatform.service.HouseService;
import com.bx.implatform.service.NotificationService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.vo.HouseReviewVO;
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
public class HouseReviewServiceImpl extends ServiceImpl<HouseReviewMapper, HouseReview> implements HouseReviewService {

    private static final int MAX_TAGS = 5;
    private static final int MAX_TAG_LENGTH = 10;

    private final ContractMapper contractMapper;
    private final UserMapper userMapper;
    private final HouseService houseService;
    private final NotificationService notificationService;
    private final SensitiveFilterUtil sensitiveFilterUtil;

    @Override
    public void submit(HouseReviewDTO dto) {
        Long userId = SessionContext.getSession().getUserId();
        Contract contract = contractMapper.selectById(dto.getContractId());
        if (Objects.isNull(contract) || !contract.getTenantId().equals(userId)) {
            throw new GlobalException("合同不存在");
        }
        if (!ContractStatus.SIGNED.code().equals(contract.getStatus())) {
            throw new GlobalException("合同签署完成后才能评价");
        }
        HouseReview review = new HouseReview();
        review.setContractId(contract.getId());
        review.setHouseId(contract.getHouseId());
        review.setLandlordId(contract.getLandlordId());
        review.setTenantId(userId);
        review.setRating(dto.getRating());
        review.setTags(normalizeTags(dto.getTags()));
        review.setContent(StrUtil.isBlank(dto.getContent()) ? "" : sensitiveFilterUtil.filter(dto.getContent().trim()));
        review.setCreatedTime(new Date());
        try {
            this.save(review);
        } catch (DuplicateKeyException e) {
            throw new GlobalException("您已评价过该合同");
        }
        House house = houseService.getById(contract.getHouseId());
        String title = Objects.isNull(house) ? "" : house.getTitle();
        notificationService.notify(contract.getLandlordId(), NotificationType.REVIEW, "收到新的租后评价",
            String.format("租客对房源「%s」给出了%d星评价", title, dto.getRating()), contract.getHouseId());
        log.info("租后评价,租客id:{},合同id:{},评分:{}", userId, contract.getId(), dto.getRating());
    }

    @Override
    public PageVO<HouseReviewVO> findByHouse(Long houseId, Long pageNo, Long pageSize) {
        LambdaQueryWrapper<HouseReview> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(HouseReview::getHouseId, houseId);
        wrapper.orderByDesc(HouseReview::getId);
        Page<HouseReview> page = this.page(new Page<>(pageNo, pageSize), wrapper);
        List<HouseReview> reviews = page.getRecords();
        if (reviews.isEmpty()) {
            return new PageVO<>(page.getTotal(), new ArrayList<>());
        }
        Set<Long> userIds = reviews.stream().map(HouseReview::getTenantId).collect(Collectors.toSet());
        Map<Long, User> userMap = userMapper.selectBatchIds(userIds).stream()
            .collect(Collectors.toMap(User::getId, Function.identity()));
        List<HouseReviewVO> vos = reviews.stream().map(r -> {
            HouseReviewVO vo = new HouseReviewVO();
            vo.setId(r.getId());
            vo.setHouseId(r.getHouseId());
            vo.setTenantId(r.getTenantId());
            vo.setRating(r.getRating());
            vo.setTags(r.getTags());
            vo.setContent(r.getContent());
            vo.setCreatedTime(r.getCreatedTime());
            User user = userMap.get(r.getTenantId());
            if (!Objects.isNull(user)) {
                vo.setTenantNickName(user.getNickName());
                vo.setTenantHeadImage(user.getHeadImageThumb());
            }
            return vo;
        }).collect(Collectors.toList());
        return new PageVO<>(page.getTotal(), vos);
    }

    private String normalizeTags(String tags) {
        if (StrUtil.isBlank(tags)) {
            return "";
        }
        return Arrays.stream(tags.split(","))
            .map(String::trim)
            .filter(StrUtil::isNotBlank)
            .map(t -> StrUtil.sub(sensitiveFilterUtil.filter(t), 0, MAX_TAG_LENGTH))
            .distinct()
            .limit(MAX_TAGS)
            .collect(Collectors.joining(","));
    }
}
