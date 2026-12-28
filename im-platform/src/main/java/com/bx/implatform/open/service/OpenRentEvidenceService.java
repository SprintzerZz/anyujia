package com.bx.implatform.open.service;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bx.implatform.entity.*;
import com.bx.implatform.enums.HouseStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.*;
import com.bx.implatform.service.impl.PrivateMessageBatchStore;
import com.bx.implatform.util.ConvUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Four-dimensional read-only rental evidence aggregator for Personal Agent.
 * Strictly enforces tenant ownership, 1-landlord-to-N-houses chat context isolation
 * (via message-level ref_house_id + business card anchors + 24h idle reset + time-window fallback),
 * sub-landlord entity risk aggregation, and PII masking.
 */
@Service
@ConditionalOnProperty(name = "open-platform.enabled", havingValue = "true")
@RequiredArgsConstructor
public class OpenRentEvidenceService {

    private static final int MSG_TYPE_TEXT = MessageType.TEXT.code();
    private static final int MSG_TYPE_HOUSE_CARD = MessageType.HOUSE_CARD.code();
    private static final int MSG_TYPE_APPOINTMENT_CARD = MessageType.APPOINTMENT_CARD.code();
    private static final int MSG_TYPE_CONTRACT_CARD = MessageType.CONTRACT_CARD.code();
    private static final int MSG_STATUS_RECALLED = 2;
    private static final int CHAT_TYPE_PRIVATE = 1;
    private static final int DELETE_BY_MESSAGE = 1;
    private static final int DELETE_BY_SESSION = 2;
    private static final int MAX_CHAT_LIMIT = 300;
    private static final long IDLE_RESET_MS = 24L * 3600 * 1000;
    private static final long TIME_WINDOW_PAD_MS = 24L * 3600 * 1000;
    private static final int SUB_LANDLORD_HOUSE_THRESHOLD = 3;

    private static final List<String> OFF_PLATFORM_KEYWORDS = List.of(
        "先转定金", "先打定金", "微信直接转", "私下转给我", "不用走平台", "绕开平台", "支付宝直接转"
    );

    private static final Pattern ID_CARD_RE = Pattern.compile("(?<!\\d)([1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx])(?!\\d)");
    private static final Pattern PHONE_RE = Pattern.compile("(?<!\\d)(1[3-9]\\d)\\d{4}(\\d{4})(?!\\d)");

    private static final Map<Integer, String> REPORT_REASON_LABELS = Map.of(
        1, "虚假房源",
        2, "价格不实",
        3, "已出租",
        4, "中介冒充房东",
        5, "其他"
    );

    private final UserMapper userMapper;
    private final ContractMapper contractMapper;
    private final HouseMapper houseMapper;
    private final LandlordApplyMapper landlordApplyMapper;
    private final HouseReportMapper houseReportMapper;
    private final HouseReviewMapper houseReviewMapper;
    private final AppointmentMapper appointmentMapper;
    private final PrivateMessageMapper privateMessageMapper;
    private final MessageDeletionMapper messageDeletionMapper;
    private final PrivateMessageBatchStore batchStore;

    public Map<String, Object> getUserProfile(Long userId) {
        User user = userMapper.selectById(userId);
        if (user == null) {
            throw new GlobalException("用户不存在");
        }
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("externalUserId", "boxim_u_" + user.getId());
        profile.put("nickName", user.getNickName());
        profile.put("isLandlord", Boolean.TRUE.equals(user.getIsLandlord()));
        return profile;
    }

    public List<Map<String, Object>> listTenantContracts(Long tenantId) {
        List<Contract> rows = contractMapper.selectList(
            new LambdaQueryWrapper<Contract>()
                .eq(Contract::getTenantId, tenantId)
                .orderByDesc(Contract::getId)
                .last("LIMIT 100")
        );
        return rows.stream().map(this::toMaskedContractSummary).toList();
    }

    public List<Map<String, Object>> listTenantAppointments(Long tenantId) {
        List<Appointment> rows = appointmentMapper.selectList(
            new LambdaQueryWrapper<Appointment>()
                .eq(Appointment::getTenantId, tenantId)
                .orderByDesc(Appointment::getAppointTime)
                .last("LIMIT 50")
        );
        List<Map<String, Object>> out = new ArrayList<>();
        for (Appointment a : rows) {
            House house = houseMapper.selectById(a.getHouseId());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("appointmentId", a.getId());
            item.put("houseId", a.getHouseId());
            item.put("landlordId", a.getLandlordId());
            item.put("appointTime", a.getAppointTime() == null ? null : a.getAppointTime().getTime());
            item.put("status", a.getStatus());
            item.put("remark", maskPii(StrUtil.nullToEmpty(a.getRemark())));
            if (house != null) {
                item.put("houseTitle", house.getTitle());
                item.put("city", house.getCity());
                item.put("district", house.getDistrict());
                item.put("community", house.getCommunity());
                item.put("address", house.getAddress());
                item.put("longitude", house.getLongitude());
                item.put("latitude", house.getLatitude());
            }
            out.add(item);
        }
        return out;
    }

    /**
     * Strictly masked landlord credit profile — NEVER returns ID card, phone number, or proof image URL.
     */
    public Map<String, Object> getLandlordCredit(Long landlordId) {
        User landlord = userMapper.selectById(landlordId);
        LandlordApply latestApply = landlordApplyMapper.selectOne(
            new LambdaQueryWrapper<LandlordApply>()
                .eq(LandlordApply::getUserId, landlordId)
                .orderByDesc(LandlordApply::getId)
                .last("LIMIT 1")
        );
        List<HouseReport> reports = houseReportMapper.selectList(
            new LambdaQueryWrapper<HouseReport>().eq(HouseReport::getLandlordId, landlordId)
        );
        List<HouseReview> reviews = houseReviewMapper.selectList(
            new LambdaQueryWrapper<HouseReview>().eq(HouseReview::getLandlordId, landlordId)
        );
        List<House> landlordHouses = houseMapper.selectList(
            new LambdaQueryWrapper<House>()
                .eq(House::getLandlordId, landlordId)
                .eq(House::getDeleted, false)
        );
        if (landlordHouses == null) {
            landlordHouses = List.of();
        }
        int totalHouseCount = landlordHouses.size();
        long activeHouseCount = landlordHouses.stream()
            .filter(h -> Integer.valueOf(HouseStatus.ONLINE.code()).equals(h.getStatus()))
            .count();
        boolean suspectedSubLandlord = totalHouseCount >= SUB_LANDLORD_HOUSE_THRESHOLD
            || activeHouseCount >= SUB_LANDLORD_HOUSE_THRESHOLD;

        long confirmedReports = reports.stream().filter(r -> Integer.valueOf(1).equals(r.getStatus())).count();
        Map<String, Long> reasonCounts = new LinkedHashMap<>();
        for (HouseReport r : reports) {
            String label = REPORT_REASON_LABELS.getOrDefault(r.getReasonType(), "其他");
            reasonCounts.merge(label, 1L, Long::sum);
        }

        double avgRating = reviews.isEmpty()
            ? 0.0
            : Math.round(reviews.stream().mapToInt(r -> r.getRating() == null ? 0 : r.getRating()).average().orElse(0.0) * 10.0) / 10.0;
        long lowRatings = reviews.stream().filter(r -> r.getRating() != null && r.getRating() <= 2).count();
        Map<String, Integer> tagFreq = new LinkedHashMap<>();
        for (HouseReview r : reviews) {
            if (StrUtil.isBlank(r.getTags())) continue;
            for (String tag : r.getTags().split(",")) {
                String t = tag.trim();
                if (StrUtil.isNotBlank(t)) {
                    tagFreq.merge(t, 1, Integer::sum);
                }
            }
        }
        List<String> topTags = tagFreq.entrySet().stream()
            .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
            .limit(6)
            .map(Map.Entry::getKey)
            .toList();

        Map<String, Object> credit = new LinkedHashMap<>();
        credit.put("landlordOpenId", "boxim_u_" + landlordId);
        credit.put("maskedName", maskRealName(latestApply != null ? latestApply.getRealName() : (landlord != null ? landlord.getNickName() : "")));
        credit.put("isVerifiedLandlord", landlord != null && Boolean.TRUE.equals(landlord.getIsLandlord()));
        credit.put("isBanned", landlord != null && Boolean.TRUE.equals(landlord.getIsBanned()));
        credit.put("applyStatus", latestApply == null ? -1 : latestApply.getStatus());
        credit.put("hasProofSubmitted", latestApply != null && StrUtil.isNotBlank(latestApply.getProofImage()));
        credit.put("totalReports", reports.size());
        credit.put("confirmedReports", confirmedReports);
        credit.put("reportReasons", reasonCounts);
        credit.put("reviewCount", reviews.size());
        credit.put("avgRating", avgRating);
        credit.put("lowRatingCount", lowRatings);
        credit.put("frequentTags", topTags);
        credit.put("totalHouseCount", totalHouseCount);
        credit.put("activeHouseCount", activeHouseCount);
        credit.put("suspectedSubLandlord", suspectedSubLandlord);
        return credit;
    }

    /**
     * Aggregates all 4 dimensions for tenant-private legal analysis:
     * 1. Masked Landlord Credit (incl. cross-house sub-landlord scale signal)
     * 2. House Info
     * 3. Contract Terms Snapshot
     * 4. House-Attributed Private Chat Logs (ref_house_id > card anchors > time-window/ambiguity)
     *    + Cross-House Person-Level Fraud Signals
     */
    public Map<String, Object> getContractEvidenceBundle(Long tenantId, Long contractId, int chatLimit) {
        Contract contract = contractMapper.selectById(contractId);
        if (contract == null || !Objects.equals(contract.getTenantId(), tenantId)) {
            throw new GlobalException("合同不存在或无权访问");
        }
        House house = houseMapper.selectById(contract.getHouseId());
        Map<String, Object> landlordCredit = getLandlordCredit(contract.getLandlordId());
        int landlordTotalHouses = ((Number) landlordCredit.getOrDefault("totalHouseCount", 0)).intValue();
        AttributedChatResult attributed = loadAttributedChat(
            tenantId,
            contract,
            landlordTotalHouses,
            Math.max(1, Math.min(chatLimit, MAX_CHAT_LIMIT))
        );

        Map<String, Object> bundle = new LinkedHashMap<>();
        bundle.put("contract", toMaskedContractDetail(contract));
        bundle.put("house", house == null ? null : toHouseMap(house));
        bundle.put("landlordCredit", landlordCredit);
        bundle.put("chatMessages", attributed.chatMessages());
        bundle.put("chatMessageCount", attributed.chatMessages().size());
        bundle.put("crossHouseSignals", attributed.crossHouseSignals());
        bundle.put("chatAttribution", attributed.summary());
        return bundle;
    }

    private record AttributedChatResult(
        List<Map<String, Object>> chatMessages,
        List<Map<String, Object>> crossHouseSignals,
        Map<String, Object> summary
    ) {}

    private record CardAnchor(Long houseId, String title, String label) {}

    private AttributedChatResult loadAttributedChat(
        Long tenantId, Contract targetContract, int landlordTotalHouseCount, int limit
    ) {
        Long landlordId = targetContract.getLandlordId();
        Long targetHouseId = targetContract.getHouseId();
        batchStore.flushConversation(tenantId, landlordId);

        // Respect tenant's message & session deletions from im_message_deletion
        List<MessageDeletion> deletions = messageDeletionMapper.selectList(
            new LambdaQueryWrapper<MessageDeletion>()
                .eq(MessageDeletion::getUserId, tenantId)
                .eq(MessageDeletion::getChatType, CHAT_TYPE_PRIVATE)
                .eq(MessageDeletion::getChatId, landlordId)
        );
        if (deletions == null) {
            deletions = List.of();
        }
        Set<Long> deletedIds = new HashSet<>();
        Date sessionClearedAt = null;
        for (MessageDeletion d : deletions) {
            if (Integer.valueOf(DELETE_BY_MESSAGE).equals(d.getDeleteType()) && d.getMessageId() != null) {
                deletedIds.add(d.getMessageId());
            } else if (Integer.valueOf(DELETE_BY_SESSION).equals(d.getDeleteType()) && d.getDeleteTime() != null) {
                if (sessionClearedAt == null || d.getDeleteTime().after(sessionClearedAt)) {
                    sessionClearedAt = d.getDeleteTime();
                }
            }
        }

        // Fetch TEXT + business cards (HOUSE_CARD / APPOINTMENT_CARD / CONTRACT_CARD) in chronological order
        int fetchLimit = Math.min(limit * 2, MAX_CHAT_LIMIT * 2);
        LambdaQueryWrapper<PrivateMessage> query = new LambdaQueryWrapper<PrivateMessage>()
            .eq(PrivateMessage::getConvKey, ConvUtil.buildConvKey(tenantId, landlordId))
            .in(
                PrivateMessage::getType,
                List.of(MSG_TYPE_TEXT, MSG_TYPE_HOUSE_CARD, MSG_TYPE_APPOINTMENT_CARD, MSG_TYPE_CONTRACT_CARD)
            )
            .ne(PrivateMessage::getStatus, MSG_STATUS_RECALLED);
        if (sessionClearedAt != null) {
            query.gt(PrivateMessage::getSendTime, sessionClearedAt);
        }
        query.orderByDesc(PrivateMessage::getSeqNo).last("LIMIT " + fetchLimit);

        List<PrivateMessage> rawRows = privateMessageMapper.selectList(query);
        List<PrivateMessage> visibleRows = new ArrayList<>();
        if (rawRows != null) {
            List<PrivateMessage> reversed = new ArrayList<>(rawRows);
            Collections.reverse(reversed);
            for (PrivateMessage m : reversed) {
                if (m.getId() != null && deletedIds.contains(m.getId())) {
                    continue;
                }
                visibleRows.add(m);
            }
        }

        // Collect all houses interacted between this tenant and landlord (for multi-house detection & time-window fallback)
        Set<Long> seenHouseIds = new LinkedHashSet<>();
        if (targetHouseId != null) {
            seenHouseIds.add(targetHouseId);
        }
        List<Long> targetEventTimes = new ArrayList<>();
        List<Long> otherHouseEventTimes = new ArrayList<>();
        if (targetContract.getCreatedTime() != null) {
            targetEventTimes.add(targetContract.getCreatedTime().getTime());
        }
        List<Appointment> pairAppointments = appointmentMapper.selectList(
            new LambdaQueryWrapper<Appointment>()
                .eq(Appointment::getTenantId, tenantId)
                .eq(Appointment::getLandlordId, landlordId)
        );
        if (pairAppointments != null) {
            for (Appointment a : pairAppointments) {
                if (a.getHouseId() != null) {
                    seenHouseIds.add(a.getHouseId());
                }
                Long t = a.getCreatedTime() != null
                    ? a.getCreatedTime().getTime()
                    : (a.getAppointTime() != null ? a.getAppointTime().getTime() : null);
                if (t != null) {
                    if (Objects.equals(a.getHouseId(), targetHouseId)) {
                        targetEventTimes.add(t);
                    } else if (a.getHouseId() != null) {
                        otherHouseEventTimes.add(t);
                    }
                }
            }
        }
        List<Contract> pairContracts = contractMapper.selectList(
            new LambdaQueryWrapper<Contract>()
                .eq(Contract::getTenantId, tenantId)
                .eq(Contract::getLandlordId, landlordId)
        );
        if (pairContracts != null) {
            for (Contract c : pairContracts) {
                if (c.getHouseId() != null) {
                    seenHouseIds.add(c.getHouseId());
                }
                if (c.getCreatedTime() != null && !Objects.equals(c.getHouseId(), targetHouseId)) {
                    otherHouseEventTimes.add(c.getCreatedTime().getTime());
                }
            }
        }

        // Pre-scan visible rows for card anchors and ref_house_id references + build readable timeline lines
        Map<Integer, CardAnchor> parsedCards = new HashMap<>();
        List<String> timelineLines = new ArrayList<>(visibleRows.size());
        for (int i = 0; i < visibleRows.size(); i++) {
            PrivateMessage m = visibleRows.get(i);
            if (m.getRefHouseId() != null) {
                seenHouseIds.add(m.getRefHouseId());
            }
            if (isCardType(m.getType())) {
                CardAnchor anchor = parseCardAnchor(m);
                parsedCards.put(i, anchor);
                if (anchor.houseId() != null) {
                    seenHouseIds.add(anchor.houseId());
                }
                timelineLines.add(anchor.label());
            } else {
                String roleLabel = Objects.equals(m.getSendId(), landlordId) ? "房东" : "租客";
                String masked = maskPii(StrUtil.nullToEmpty(m.getContent()));
                timelineLines.add(roleLabel + "：" + StrUtil.subPre(masked, 80));
            }
        }

        boolean multiHouseContext = seenHouseIds.size() > 1 || landlordTotalHouseCount > 1;
        long targetMinTime = targetEventTimes.stream().mapToLong(Long::longValue).min().orElse(Long.MAX_VALUE);
        long targetMaxTime = targetEventTimes.stream().mapToLong(Long::longValue).max().orElse(Long.MIN_VALUE);

        // State machine attribution: Priority 1 ref_house_id > Priority 2 card anchor (with 24h idle reset) > Priority 3 single/multi-house fallback
        Long activeCardHouseId = null;
        String activeCardTitle = null;
        Date prevMsgTime = null;
        int matchedCount = 0;
        int ambiguousCount = 0;
        int excludedOtherHouseCount = 0;
        int refHouseIdCount = 0;
        int cardAnchorCount = 0;

        List<Map<String, Object>> keptMessages = new ArrayList<>();
        List<Map<String, Object>> crossHouseSignals = new ArrayList<>();

        for (int i = 0; i < visibleRows.size(); i++) {
            PrivateMessage m = visibleRows.get(i);
            if (isCardType(m.getType())) {
                CardAnchor anchor = parsedCards.get(i);
                if (anchor != null && anchor.houseId() != null) {
                    activeCardHouseId = anchor.houseId();
                    activeCardTitle = anchor.title();
                }
                if (m.getSendTime() != null) {
                    prevMsgTime = m.getSendTime();
                }
                continue;
            }

            if (prevMsgTime != null && m.getSendTime() != null
                && (m.getSendTime().getTime() - prevMsgTime.getTime()) > IDLE_RESET_MS) {
                activeCardHouseId = null;
                activeCardTitle = null;
            }
            if (m.getSendTime() != null) {
                prevMsgTime = m.getSendTime();
            }

            String attribution;
            String attributionSource;
            Long attributedHouseId;
            String attributedHouseTitle = "";

            if (m.getRefHouseId() != null) {
                refHouseIdCount++;
                attributedHouseId = m.getRefHouseId();
                if (Objects.equals(m.getRefHouseId(), targetHouseId)) {
                    attribution = "MATCHED_TARGET";
                    attributionSource = "REF_HOUSE_ID";
                } else {
                    attribution = "OTHER_HOUSE";
                    attributionSource = "REF_HOUSE_ID";
                }
            } else if (activeCardHouseId != null) {
                cardAnchorCount++;
                attributedHouseId = activeCardHouseId;
                attributedHouseTitle = StrUtil.nullToEmpty(activeCardTitle);
                if (Objects.equals(activeCardHouseId, targetHouseId)) {
                    attribution = "MATCHED_TARGET";
                    attributionSource = "CARD_ANCHOR";
                } else {
                    attribution = "OTHER_HOUSE";
                    attributionSource = "CARD_ANCHOR";
                }
            } else if (!multiHouseContext) {
                attribution = "MATCHED_TARGET";
                attributionSource = "SINGLE_HOUSE_CONV";
                attributedHouseId = targetHouseId;
            } else {
                attribution = "AMBIGUOUS";
                attributedHouseId = null;
                boolean inCleanTargetWindow = isInCleanTargetWindow(
                    m.getSendTime(), targetMinTime, targetMaxTime, otherHouseEventTimes
                );
                attributionSource = inCleanTargetWindow ? "TIME_WINDOW_ONLY" : "UNANCHORED_MULTI_HOUSE";
            }

            String senderRole = Objects.equals(m.getSendId(), landlordId) ? "LANDLORD" : "TENANT";
            String maskedContent = maskPii(StrUtil.nullToEmpty(m.getContent()));

            if ("OTHER_HOUSE".equals(attribution)) {
                excludedOtherHouseCount++;
                // Preserve cross-house person-level fraud signals (e.g. soliciting off-platform transfer)
                if ("LANDLORD".equals(senderRole) && containsOffPlatformKeyword(maskedContent)) {
                    Map<String, Object> signal = new LinkedHashMap<>();
                    signal.put("signalType", "OFF_PLATFORM_PAYMENT");
                    signal.put("messageId", m.getId());
                    signal.put("seqNo", m.getSeqNo());
                    signal.put("attributedHouseId", attributedHouseId);
                    signal.put("attributedHouseTitle", attributedHouseTitle);
                    signal.put("attributionSource", attributionSource);
                    signal.put("content", maskedContent);
                    signal.put("sendTime", m.getSendTime() == null ? null : m.getSendTime().getTime());
                    crossHouseSignals.add(signal);
                }
                continue;
            }

            if ("MATCHED_TARGET".equals(attribution)) {
                matchedCount++;
            } else {
                ambiguousCount++;
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("messageId", m.getId());
            item.put("seqNo", m.getSeqNo());
            item.put("senderRole", senderRole);
            item.put("content", maskedContent);
            item.put("sendTime", m.getSendTime() == null ? null : m.getSendTime().getTime());
            item.put("refHouseId", m.getRefHouseId());
            item.put("attribution", attribution);
            item.put("attributionSource", attributionSource);
            item.put("attributedHouseId", attributedHouseId);
            item.put("attributedHouseTitle", attributedHouseTitle);
            item.put("contextMessages", buildContextWindow(timelineLines, i));
            keptMessages.add(item);
        }

        if (keptMessages.size() > limit) {
            keptMessages = new ArrayList<>(keptMessages.subList(keptMessages.size() - limit, keptMessages.size()));
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("targetHouseId", targetHouseId);
        summary.put("multiHouseContext", multiHouseContext);
        summary.put("matchedCount", matchedCount);
        summary.put("ambiguousCount", ambiguousCount);
        summary.put("excludedOtherHouseCount", excludedOtherHouseCount);
        summary.put("refHouseIdCount", refHouseIdCount);
        summary.put("cardAnchorCount", cardAnchorCount);
        summary.put("anchorCount", parsedCards.size());
        summary.put("seenHouseIds", new ArrayList<>(seenHouseIds));
        return new AttributedChatResult(keptMessages, crossHouseSignals, summary);
    }

    private static boolean isCardType(Integer type) {
        return Integer.valueOf(MSG_TYPE_HOUSE_CARD).equals(type)
            || Integer.valueOf(MSG_TYPE_APPOINTMENT_CARD).equals(type)
            || Integer.valueOf(MSG_TYPE_CONTRACT_CARD).equals(type);
    }

    private static CardAnchor parseCardAnchor(PrivateMessage m) {
        Long houseId = m.getRefHouseId();
        String title = "";
        try {
            JSONObject obj = JSON.parseObject(m.getContent());
            if (obj != null) {
                if (houseId == null) {
                    houseId = obj.getLong("houseId");
                }
                title = StrUtil.nullToEmpty(obj.getString("title"));
            }
        } catch (Exception ignored) {
            // Malformed card JSON gracefully degrades to refHouseId or null
        }
        String kind = Integer.valueOf(MSG_TYPE_HOUSE_CARD).equals(m.getType()) ? "房源卡片"
            : Integer.valueOf(MSG_TYPE_APPOINTMENT_CARD).equals(m.getType()) ? "预约看房卡片" : "电子合同卡片";
        String label = "[" + kind + (StrUtil.isNotBlank(title) ? ": " + title : (houseId != null ? " #" + houseId : "")) + "]";
        return new CardAnchor(houseId, title, label);
    }

    private static boolean isInCleanTargetWindow(
        Date sendTime, long targetMinTime, long targetMaxTime, List<Long> otherHouseEventTimes
    ) {
        if (sendTime == null || targetMinTime == Long.MAX_VALUE) {
            return false;
        }
        long ts = sendTime.getTime();
        if (ts < targetMinTime - TIME_WINDOW_PAD_MS || ts > targetMaxTime + TIME_WINDOW_PAD_MS) {
            return false;
        }
        for (Long other : otherHouseEventTimes) {
            if (Math.abs(ts - other) <= TIME_WINDOW_PAD_MS) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsOffPlatformKeyword(String content) {
        if (StrUtil.isBlank(content)) {
            return false;
        }
        for (String kw : OFF_PLATFORM_KEYWORDS) {
            if (content.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> buildContextWindow(List<String> timelineLines, int idx) {
        int start = Math.max(0, idx - 2);
        int end = Math.min(timelineLines.size() - 1, idx + 1);
        List<String> out = new ArrayList<>(end - start + 1);
        for (int j = start; j <= end; j++) {
            out.add(timelineLines.get(j));
        }
        return out;
    }

    private Map<String, Object> toMaskedContractSummary(Contract c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("contractId", c.getId());
        m.put("contractNo", c.getContractNo());
        m.put("houseId", c.getHouseId());
        m.put("landlordId", c.getLandlordId());
        m.put("landlordMaskedName", maskRealName(c.getLandlordName()));
        m.put("houseAddress", c.getHouseAddress());
        m.put("houseLayout", c.getHouseLayout());
        m.put("rentPrice", c.getRentPrice());
        m.put("deposit", c.getDeposit());
        m.put("payType", c.getPayType());
        m.put("startDate", c.getStartDate() == null ? null : c.getStartDate().toString());
        m.put("endDate", c.getEndDate() == null ? null : c.getEndDate().toString());
        m.put("status", c.getStatus());
        return m;
    }

    private Map<String, Object> toMaskedContractDetail(Contract c) {
        Map<String, Object> m = toMaskedContractSummary(c);
        m.put("terms", maskPii(StrUtil.nullToEmpty(c.getTerms())));
        m.put("signedTime", c.getSignedTime() == null ? null : c.getSignedTime().getTime());
        String snapshot = String.format(
            "合同编号：%s\n房屋地址：%s（%s）\n月租金：%d元，押金：%d元，付款方式：%s\n租期：%s 至 %s\n补充条款：%s",
            c.getContractNo(),
            StrUtil.nullToEmpty(c.getHouseAddress()),
            StrUtil.nullToEmpty(c.getHouseLayout()),
            c.getRentPrice() == null ? 0 : c.getRentPrice(),
            c.getDeposit() == null ? 0 : c.getDeposit(),
            StrUtil.nullToEmpty(c.getPayType()),
            c.getStartDate(),
            c.getEndDate(),
            maskPii(StrUtil.isBlank(c.getTerms()) ? "无" : c.getTerms())
        );
        m.put("snapshotText", snapshot);
        return m;
    }

    private Map<String, Object> toHouseMap(House h) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("houseId", h.getId());
        m.put("title", h.getTitle());
        m.put("province", h.getProvince());
        m.put("city", h.getCity());
        m.put("district", h.getDistrict());
        m.put("community", h.getCommunity());
        m.put("address", h.getAddress());
        m.put("longitude", h.getLongitude());
        m.put("latitude", h.getLatitude());
        m.put("rentType", h.getRentType());
        m.put("rooms", h.getRooms());
        m.put("halls", h.getHalls());
        m.put("baths", h.getBaths());
        m.put("area", h.getArea());
        m.put("floor", h.getFloor());
        m.put("orientation", h.getOrientation());
        m.put("price", h.getPrice());
        m.put("payType", h.getPayType());
        m.put("facilities", h.getFacilities());
        m.put("description", maskPii(StrUtil.nullToEmpty(h.getDescription())));
        m.put("status", h.getStatus());
        return m;
    }

    public static String maskRealName(String name) {
        if (StrUtil.isBlank(name)) {
            return "未知";
        }
        String trimmed = name.trim();
        return trimmed.charAt(0) + "*".repeat(Math.max(1, trimmed.length() - 1));
    }

    public static String maskPii(String text) {
        if (StrUtil.isBlank(text)) {
            return "";
        }
        String masked = ID_CARD_RE.matcher(text).replaceAll(r -> {
            String g = r.group(1);
            return g.substring(0, 4) + "**********" + g.substring(g.length() - 4);
        });
        return PHONE_RE.matcher(masked).replaceAll("$1****$2");
    }
}
