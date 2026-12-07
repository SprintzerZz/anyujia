package com.bx.implatform.service.impl;

import com.bx.implatform.service.BlacklistService;

import cn.hutool.core.date.DateUtil;
import cn.hutool.core.util.RandomUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.implatform.config.props.StorageProperties;
import com.bx.implatform.dto.ContractCreateDTO;
import com.bx.implatform.dto.ContractRejectDTO;
import com.bx.implatform.dto.ContractSignDTO;
import com.bx.implatform.entity.*;
import com.bx.implatform.enums.ContractStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.enums.NotificationType;
import com.bx.implatform.enums.ReviewStatus;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.*;
import com.bx.implatform.open.service.OpenWebhookService;
import com.bx.implatform.service.ContractService;
import com.bx.implatform.service.FriendService;
import com.bx.implatform.service.HouseService;
import com.bx.implatform.service.NotificationService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.thirdparty.storage.FileStorageAPI;
import com.bx.implatform.util.ContractPdfGenerator;
import com.bx.implatform.util.RentMessageSender;
import com.bx.implatform.util.RentRoleChecker;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.vo.ContractCandidateVO;
import com.bx.implatform.vo.ContractCardVO;
import com.bx.implatform.vo.ContractVO;
import com.bx.implatform.vo.PageVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ContractServiceImpl extends ServiceImpl<ContractMapper, Contract> implements ContractService {

    /**
     * 民法典规定租赁期限不得超过二十年
     */
    private static final int MAX_LEASE_YEARS = 20;

    private final HouseService houseService;
    private final FriendService friendService;
    private final NotificationService notificationService;
    private final HouseConsultMapper houseConsultMapper;
    private final AppointmentMapper appointmentMapper;
    private final LandlordApplyMapper landlordApplyMapper;
    private final HouseReviewMapper houseReviewMapper;
    private final UserMapper userMapper;
    private final RentMessageSender rentMessageSender;
    private final RentRoleChecker roleChecker;
    private final SensitiveFilterUtil sensitiveFilterUtil;
    private final FileStorageAPI fileStorageAPI;
    private final StorageProperties storageProps;
    private final ContractPdfGenerator pdfGenerator;
    private final BlacklistService blacklistService;
    private final ObjectProvider<OpenWebhookService> openWebhookServiceProvider;
    private final TransactionTemplate transactionTemplate;

    @Override
    public List<ContractCandidateVO> findCandidates(Long houseId) {
        Long userId = SessionContext.getSession().getUserId();
        House house = getOwnHouse(houseId, userId);
        Set<Long> tenantIds = findCandidateIds(house.getId());
        if (tenantIds.isEmpty()) {
            return new ArrayList<>();
        }
        return userMapper.selectBatchIds(tenantIds).stream().map(u -> {
            ContractCandidateVO vo = new ContractCandidateVO();
            vo.setId(u.getId());
            vo.setNickName(u.getNickName());
            vo.setHeadImage(u.getHeadImageThumb());
            return vo;
        }).collect(Collectors.toList());
    }

    @Override
    public ContractVO create(ContractCreateDTO dto) {
        Long landlordId = SessionContext.getSession().getUserId();
        roleChecker.requireLandlord(landlordId);
        House house = getOwnHouse(dto.getHouseId(), landlordId);
        if (dto.getTenantId().equals(landlordId)) {
            throw new GlobalException("不能与自己签约");
        }
        blacklistService.checkInteraction(landlordId, dto.getTenantId(), "对方暂不接受您的合同");
        if (!findCandidateIds(house.getId()).contains(dto.getTenantId())) {
            throw new GlobalException("只能与咨询或预约过该房源的租客签约");
        }
        LocalDate start = parseDate(dto.getStartDate(), "起租日期");
        LocalDate end = parseDate(dto.getEndDate(), "到期日期");
        if (start.isBefore(LocalDate.now())) {
            throw new GlobalException("起租日期不能早于今天");
        }
        if (!end.isAfter(start)) {
            throw new GlobalException("到期日期必须晚于起租日期");
        }
        if (end.isAfter(start.plusYears(MAX_LEASE_YEARS))) {
            throw new GlobalException("租赁期限不能超过20年");
        }
        LambdaQueryWrapper<Contract> dupWrapper = Wrappers.lambdaQuery();
        dupWrapper.eq(Contract::getHouseId, house.getId());
        dupWrapper.eq(Contract::getTenantId, dto.getTenantId());
        dupWrapper.eq(Contract::getStatus, ContractStatus.PENDING.code());
        if (this.exists(dupWrapper)) {
            throw new GlobalException("已有一份待该租客签署的合同,请勿重复发起");
        }
        checkSignImage(dto.getSignImage());
        LandlordApply apply = findApprovedApply(landlordId);
        Contract contract = new Contract();
        contract.setContractNo("ZL" + DateUtil.format(new Date(), "yyyyMMddHHmmss") + RandomUtil.randomNumbers(4));
        contract.setHouseId(house.getId());
        contract.setLandlordId(landlordId);
        contract.setTenantId(dto.getTenantId());
        contract.setHouseAddress(buildAddress(house));
        contract.setHouseLayout(String.format("%d室%d厅%d卫,%s平方米", house.getRooms(), house.getHalls(),
            house.getBaths(), house.getArea().stripTrailingZeros().toPlainString()));
        contract.setRentPrice(dto.getRentPrice());
        contract.setDeposit(dto.getDeposit());
        contract.setPayType(sensitiveFilterUtil.filter(dto.getPayType().trim()));
        contract.setStartDate(start);
        contract.setEndDate(end);
        contract.setTerms(StrUtil.isBlank(dto.getTerms()) ? "" : sensitiveFilterUtil.filter(dto.getTerms().trim()));
        contract.setLandlordName(apply.getRealName());
        contract.setLandlordIdCard(apply.getIdCardNo());
        contract.setLandlordPhone(apply.getPhone());
        contract.setLandlordSignUrl(dto.getSignImage());
        contract.setTenantName("");
        contract.setTenantIdCard("");
        contract.setTenantPhone("");
        contract.setTenantSignUrl("");
        contract.setPdfKey("");
        contract.setStatus(ContractStatus.PENDING.code());
        contract.setRejectReason("");
        contract.setCreatedTime(new Date());
        contract.setUpdatedTime(new Date());
        // 合同落库、站内通知与开放平台 Webhook Outbox 在同一本地事务内原子提交，
        // 避免长事务持有连接（MinIO/签名校验在事务前，IM 卡片推送在事务提交后）
        transactionTemplate.executeWithoutResult(status -> {
            this.save(contract);
            notificationService.notify(dto.getTenantId(), NotificationType.CONTRACT, "收到租赁合同",
                String.format("房东发起了房源「%s」的租赁合同,请核对后签署", house.getTitle()), contract.getId());
            openWebhookServiceProvider.ifAvailable(wh -> wh.publishTenantEvent(
                dto.getTenantId(),
                "CONTRACT_PENDING_SIGN",
                Map.of(
                    "contractId", contract.getId(),
                    "contractNo", contract.getContractNo(),
                    "houseId", house.getId(),
                    "houseTitle", house.getTitle(),
                    "rentPrice", contract.getRentPrice(),
                    "deposit", contract.getDeposit()
                )
            ));
        });
        if (!friendService.isFriend(landlordId, dto.getTenantId()) || !friendService.isFriend(dto.getTenantId(), landlordId)) {
            friendService.addFriend(landlordId, dto.getTenantId());
        }
        sendCard(contract, house, landlordId, dto.getTenantId(), "");
        log.info("发起合同,房东id:{},租客id:{},合同id:{}", landlordId, dto.getTenantId(), contract.getId());
        return toVOs(List.of(contract)).get(0);
    }

    @Override
    public ContractVO sign(ContractSignDTO dto) {
        Long userId = SessionContext.getSession().getUserId();
        Contract contract = getForTenant(dto.getId(), userId);
        byte[] tenantSign = checkSignImage(dto.getSignImage());
        byte[] landlordSign = loadImage(contract.getLandlordSignUrl());
        contract.setTenantName(dto.getRealName().trim());
        contract.setTenantIdCard(dto.getIdCardNo().toUpperCase());
        contract.setTenantPhone(dto.getPhone());
        contract.setTenantSignUrl(dto.getSignImage());
        Date signTime = new Date();
        // PDF在更新状态前生成,生成失败时合同保持待签署,租客可重试
        byte[] pdf = pdfGenerator.generate(contract, landlordSign, tenantSign, signTime);
        String objectName = fileStorageAPI.upload(storageProps.getFilePath(), contract.getContractNo() + ".pdf", pdf,
            "application/pdf");
        if (StrUtil.isBlank(objectName)) {
            throw new GlobalException("合同保存失败,请稍后重试");
        }
        String pdfKey = storageProps.getFilePath() + "/" + objectName;
        LambdaUpdateWrapper<Contract> wrapper = Wrappers.lambdaUpdate();
        wrapper.eq(Contract::getId, contract.getId());
        wrapper.eq(Contract::getStatus, ContractStatus.PENDING.code());
        wrapper.set(Contract::getStatus, ContractStatus.SIGNED.code());
        wrapper.set(Contract::getTenantName, contract.getTenantName());
        wrapper.set(Contract::getTenantIdCard, contract.getTenantIdCard());
        wrapper.set(Contract::getTenantPhone, contract.getTenantPhone());
        wrapper.set(Contract::getTenantSignUrl, contract.getTenantSignUrl());
        wrapper.set(Contract::getPdfKey, pdfKey);
        wrapper.set(Contract::getSignedTime, signTime);
        wrapper.set(Contract::getUpdatedTime, signTime);
        House house = houseService.getById(contract.getHouseId());
        try {
            // 合同状态 CAS 更新、站内通知与 Webhook Outbox 在同一本地事务内原子提交；
            // 若发生并发冲突或事务回滚，则清理已上传的孤儿 PDF
            transactionTemplate.executeWithoutResult(status -> {
                if (!this.update(wrapper)) {
                    throw new GlobalException("合同状态已变化,请刷新后重试");
                }
                contract.setStatus(ContractStatus.SIGNED.code());
                contract.setPdfKey(pdfKey);
                contract.setSignedTime(signTime);
                notificationService.notify(contract.getLandlordId(), NotificationType.CONTRACT, "租赁合同已签署",
                    String.format("租客已签署房源「%s」的租赁合同,可在\"我的合同\"中下载", house.getTitle()), contract.getId());
                openWebhookServiceProvider.ifAvailable(wh -> wh.publishTenantEvent(
                    userId,
                    "CONTRACT_SIGNED",
                    Map.of(
                        "contractId", contract.getId(),
                        "contractNo", contract.getContractNo(),
                        "houseId", house.getId(),
                        "houseTitle", house.getTitle(),
                        "rentPrice", contract.getRentPrice(),
                        "payType", contract.getPayType(),
                        "startDate", contract.getStartDate().toString(),
                        "endDate", contract.getEndDate().toString()
                    )
                ));
            });
        } catch (RuntimeException | Error e) {
            fileStorageAPI.remove(pdfKey);
            throw e;
        }
        sendCard(contract, house, userId, contract.getLandlordId(), "");
        log.info("签署合同,租客id:{},合同id:{}", userId, contract.getId());
        return toVOs(List.of(contract)).get(0);
    }

    @Override
    public void reject(ContractRejectDTO dto) {
        Long userId = SessionContext.getSession().getUserId();
        Contract contract = getForTenant(dto.getId(), userId);
        String reason = sensitiveFilterUtil.filter(dto.getReason().trim());
        changeStatus(contract, ContractStatus.REJECTED, reason);
        House house = houseService.getById(contract.getHouseId());
        sendCard(contract, house, userId, contract.getLandlordId(), reason);
        notificationService.notify(contract.getLandlordId(), NotificationType.CONTRACT, "租赁合同被拒签",
            String.format("租客拒签了房源「%s」的租赁合同,原因:%s", house.getTitle(), reason), contract.getId());
    }

    @Override
    public void cancel(Long id) {
        Long userId = SessionContext.getSession().getUserId();
        Contract contract = this.getById(id);
        if (Objects.isNull(contract) || !contract.getLandlordId().equals(userId)) {
            throw new GlobalException("合同不存在");
        }
        if (!ContractStatus.PENDING.code().equals(contract.getStatus())) {
            throw new GlobalException("只能撤销待签署的合同");
        }
        changeStatus(contract, ContractStatus.CANCELED, "");
        House house = houseService.getById(contract.getHouseId());
        sendCard(contract, house, userId, contract.getTenantId(), "");
        notificationService.notify(contract.getTenantId(), NotificationType.CONTRACT, "租赁合同已撤销",
            String.format("房东撤销了房源「%s」的租赁合同", house.getTitle()), contract.getId());
    }

    @Override
    public ContractVO findById(Long id) {
        return toVOs(List.of(getVisible(id))).get(0);
    }

    @Override
    public byte[] loadPdf(Long id) {
        Contract contract = getVisible(id);
        if (StrUtil.isBlank(contract.getPdfKey())) {
            throw new GlobalException("合同尚未签署完成");
        }
        byte[] data = fileStorageAPI.getObject(contract.getPdfKey());
        if (Objects.isNull(data)) {
            throw new GlobalException("合同文件读取失败");
        }
        return data;
    }

    @Override
    public PageVO<ContractVO> findAsTenant(Integer status, Long pageNo, Long pageSize) {
        Long userId = SessionContext.getSession().getUserId();
        LambdaQueryWrapper<Contract> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(Contract::getTenantId, userId);
        wrapper.eq(!Objects.isNull(status), Contract::getStatus, status);
        wrapper.orderByDesc(Contract::getId);
        Page<Contract> page = this.page(new Page<>(pageNo, pageSize), wrapper);
        return new PageVO<>(page.getTotal(), toVOs(page.getRecords()));
    }

    @Override
    public PageVO<ContractVO> findAsLandlord(Integer status, Long pageNo, Long pageSize) {
        Long userId = SessionContext.getSession().getUserId();
        LambdaQueryWrapper<Contract> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(Contract::getLandlordId, userId);
        wrapper.eq(!Objects.isNull(status), Contract::getStatus, status);
        wrapper.orderByDesc(Contract::getId);
        Page<Contract> page = this.page(new Page<>(pageNo, pageSize), wrapper);
        return new PageVO<>(page.getTotal(), toVOs(page.getRecords()));
    }

    private Set<Long> findCandidateIds(Long houseId) {
        Set<Long> ids = new HashSet<>();
        LambdaQueryWrapper<HouseConsult> consultWrapper = Wrappers.lambdaQuery();
        consultWrapper.eq(HouseConsult::getHouseId, houseId);
        consultWrapper.select(HouseConsult::getTenantId);
        houseConsultMapper.selectList(consultWrapper).forEach(c -> ids.add(c.getTenantId()));
        LambdaQueryWrapper<Appointment> appointWrapper = Wrappers.lambdaQuery();
        appointWrapper.eq(Appointment::getHouseId, houseId);
        appointWrapper.select(Appointment::getTenantId);
        appointmentMapper.selectList(appointWrapper).forEach(a -> ids.add(a.getTenantId()));
        return ids;
    }

    private House getOwnHouse(Long houseId, Long userId) {
        House house = houseService.getById(houseId);
        if (Objects.isNull(house) || house.getDeleted() || !house.getLandlordId().equals(userId)) {
            throw new GlobalException("房源不存在");
        }
        return house;
    }

    private Contract getForTenant(Long id, Long userId) {
        Contract contract = this.getById(id);
        if (Objects.isNull(contract) || !contract.getTenantId().equals(userId)) {
            throw new GlobalException("合同不存在");
        }
        if (!ContractStatus.PENDING.code().equals(contract.getStatus())) {
            throw new GlobalException("该合同已处理");
        }
        return contract;
    }

    private Contract getVisible(Long id) {
        Long userId = SessionContext.getSession().getUserId();
        Contract contract = this.getById(id);
        if (Objects.isNull(contract)) {
            throw new GlobalException("合同不存在");
        }
        boolean isParty = contract.getLandlordId().equals(userId) || contract.getTenantId().equals(userId);
        if (!isParty && !roleChecker.isAdmin(userId)) {
            throw new GlobalException("合同不存在");
        }
        return contract;
    }

    private void changeStatus(Contract contract, ContractStatus to, String reason) {
        LambdaUpdateWrapper<Contract> wrapper = Wrappers.lambdaUpdate();
        wrapper.eq(Contract::getId, contract.getId());
        wrapper.eq(Contract::getStatus, ContractStatus.PENDING.code());
        wrapper.set(Contract::getStatus, to.code());
        wrapper.set(Contract::getRejectReason, reason);
        wrapper.set(Contract::getUpdatedTime, new Date());
        if (!this.update(wrapper)) {
            throw new GlobalException("合同状态已变化,请刷新后重试");
        }
        contract.setStatus(to.code());
        contract.setRejectReason(reason);
    }

    private LocalDate parseDate(String text, String name) {
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            throw new GlobalException(name + "不正确");
        }
    }

    private LandlordApply findApprovedApply(Long userId) {
        LambdaQueryWrapper<LandlordApply> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(LandlordApply::getUserId, userId);
        wrapper.eq(LandlordApply::getStatus, ReviewStatus.APPROVED.code());
        wrapper.orderByDesc(LandlordApply::getId);
        wrapper.last("limit 1");
        LandlordApply apply = landlordApplyMapper.selectOne(wrapper);
        if (Objects.isNull(apply)) {
            throw new GlobalException("未找到您的房东认证信息");
        }
        return apply;
    }

    /**
     * 签名必须是本系统存储中的图片,同时校验能读取,避免签署时才发现图片失效
     */
    private byte[] checkSignImage(String url) {
        return loadImage(url);
    }

    private byte[] loadImage(String url) {
        String key = fileStorageAPI.resolveObjectKey(url);
        byte[] data = StrUtil.isBlank(key) ? null : fileStorageAPI.getObject(key);
        if (Objects.isNull(data) || data.length == 0) {
            throw new GlobalException("签名图片无效,请重新签名");
        }
        return data;
    }

    private String buildAddress(House house) {
        StringBuilder sb = new StringBuilder();
        if (!StrUtil.equals(house.getProvince(), house.getCity())) {
            sb.append(StrUtil.nullToEmpty(house.getProvince()));
        }
        sb.append(StrUtil.nullToEmpty(house.getCity()));
        sb.append(StrUtil.nullToEmpty(house.getDistrict()));
        sb.append(StrUtil.nullToEmpty(house.getCommunity()));
        if (StrUtil.isNotBlank(house.getAddress())) {
            sb.append(house.getAddress());
        }
        return sb.toString();
    }

    private void sendCard(Contract contract, House house, Long sendId, Long recvId, String reason) {
        ContractCardVO card = new ContractCardVO();
        card.setContractId(contract.getId());
        card.setHouseId(contract.getHouseId());
        card.setLandlordId(contract.getLandlordId());
        card.setTenantId(contract.getTenantId());
        card.setTitle(Objects.isNull(house) ? "" : house.getTitle());
        card.setCoverImage(Objects.isNull(house) ? "" : house.getCoverImage());
        card.setRentPrice(contract.getRentPrice());
        card.setStartDate(contract.getStartDate().toString());
        card.setEndDate(contract.getEndDate().toString());
        card.setStatus(contract.getStatus());
        card.setStatusText(ContractStatus.fromCode(contract.getStatus()).desc());
        card.setReason(reason);
        rentMessageSender.send(sendId, null, recvId, MessageType.CONTRACT_CARD, card);
    }

    private static String maskIdCard(String idCard) {
        if (StrUtil.isBlank(idCard) || idCard.length() < 8) {
            return StrUtil.nullToEmpty(idCard);
        }
        return idCard.substring(0, 4) + "**********" + idCard.substring(idCard.length() - 4);
    }

    private List<ContractVO> toVOs(List<Contract> contracts) {
        if (contracts.isEmpty()) {
            return new ArrayList<>();
        }
        Set<Long> houseIds = contracts.stream().map(Contract::getHouseId).collect(Collectors.toSet());
        Map<Long, House> houseMap = houseService.listByIds(houseIds).stream()
            .collect(Collectors.toMap(House::getId, Function.identity()));
        Set<Long> userIds = new HashSet<>();
        contracts.forEach(c -> {
            userIds.add(c.getLandlordId());
            userIds.add(c.getTenantId());
        });
        Map<Long, User> userMap = userMapper.selectBatchIds(userIds).stream()
            .collect(Collectors.toMap(User::getId, Function.identity()));
        Set<Long> contractIds = contracts.stream().map(Contract::getId).collect(Collectors.toSet());
        LambdaQueryWrapper<HouseReview> reviewWrapper = Wrappers.lambdaQuery();
        reviewWrapper.in(HouseReview::getContractId, contractIds);
        reviewWrapper.select(HouseReview::getContractId);
        Set<Long> reviewedIds = houseReviewMapper.selectList(reviewWrapper).stream().map(HouseReview::getContractId)
            .collect(Collectors.toSet());
        return contracts.stream().map(c -> {
            ContractVO vo = new ContractVO();
            vo.setId(c.getId());
            vo.setContractNo(c.getContractNo());
            vo.setHouseId(c.getHouseId());
            vo.setHouseAddress(c.getHouseAddress());
            vo.setHouseLayout(c.getHouseLayout());
            vo.setLandlordId(c.getLandlordId());
            vo.setLandlordName(c.getLandlordName());
            vo.setLandlordPhone(c.getLandlordPhone());
            vo.setLandlordIdCard(maskIdCard(c.getLandlordIdCard()));
            vo.setLandlordSignUrl(c.getLandlordSignUrl());
            vo.setTenantId(c.getTenantId());
            vo.setTenantName(c.getTenantName());
            vo.setTenantPhone(c.getTenantPhone());
            vo.setTenantIdCard(maskIdCard(c.getTenantIdCard()));
            vo.setTenantSignUrl(c.getTenantSignUrl());
            vo.setRentPrice(c.getRentPrice());
            vo.setDeposit(c.getDeposit());
            vo.setPayType(c.getPayType());
            vo.setStartDate(c.getStartDate().toString());
            vo.setEndDate(c.getEndDate().toString());
            vo.setTerms(c.getTerms());
            vo.setStatus(c.getStatus());
            vo.setStatusText(ContractStatus.fromCode(c.getStatus()).desc());
            vo.setRejectReason(c.getRejectReason());
            vo.setHasPdf(StrUtil.isNotBlank(c.getPdfKey()));
            vo.setReviewed(reviewedIds.contains(c.getId()));
            vo.setSignedTime(c.getSignedTime());
            vo.setCreatedTime(c.getCreatedTime());
            House house = houseMap.get(c.getHouseId());
            if (!Objects.isNull(house)) {
                vo.setHouseTitle(house.getTitle());
                vo.setHouseCover(house.getCoverImage());
            }
            User landlord = userMap.get(c.getLandlordId());
            if (!Objects.isNull(landlord)) {
                vo.setLandlordNickName(landlord.getNickName());
            }
            User tenant = userMap.get(c.getTenantId());
            if (!Objects.isNull(tenant)) {
                vo.setTenantNickName(tenant.getNickName());
            }
            return vo;
        }).collect(Collectors.toList());
    }
}
