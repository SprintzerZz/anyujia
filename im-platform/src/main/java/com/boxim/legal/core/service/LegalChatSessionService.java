package com.boxim.legal.core.service;

import com.boxim.legal.api.domain.dto.ContractRegisterReqDTO;
import com.boxim.legal.api.domain.vo.ContractVO;
import com.boxim.legal.chat.feign.LegalChatGateway;
import com.boxim.legal.core.constants.LegalConstants;
import com.boxim.legal.core.domain.entity.LegalChatSession;
import com.boxim.legal.core.domain.model.ParsedBlock;
import com.boxim.legal.core.domain.model.ParsedDocument;
import com.boxim.legal.core.mapper.LegalChatSessionMapper;
import com.bx.implatform.config.props.StorageProperties;
import com.bx.implatform.entity.Contract;
import com.bx.implatform.entity.FileInfo;
import com.bx.implatform.entity.House;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.FileType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.ContractMapper;
import com.bx.implatform.mapper.FileInfoMapper;
import com.bx.implatform.mapper.HouseMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.thirdparty.storage.FileStorageAPI;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Legal assistant sessions opened from a private chat; the session ID is the evidence conversation ID. */
@Service
@RequiredArgsConstructor
public class LegalChatSessionService {
    static final String CHAT_ONLY_TEXT = "（租客未提供书面合同。本次仅根据双方聊天记录和房源信息分析，"
            + "结论不代表对任何合同条款的审查。）";

    private final LegalChatSessionMapper sessions;
    private final LegalChatGateway chat;
    private final ContractMapper rentContracts;
    private final HouseMapper houses;
    private final UserMapper users;
    private final FileInfoMapper fileInfos;
    private final FileStorageAPI storage;
    private final StorageProperties storageProperties;
    private final LegalDocumentParsingService parser;
    private final LegalContractService contracts;
    private final ObjectMapper objectMapper;

    public record ChatFile(String messageId, String name, Long size, Long sendTime, boolean fromSelf) { }

    @Transactional(rollbackFor = Exception.class)
    public LegalChatSession open(Long tenantId, Long peerId) {
        if (peerId == null || Objects.equals(tenantId, peerId) || users.selectById(peerId) == null) {
            throw new GlobalException("聊天对象不存在");
        }
        LegalChatSession session = find(tenantId, peerId);
        Long houseId = resolveHouse(tenantId, peerId);
        if (session == null) {
            session = new LegalChatSession();
            session.setTenantId(tenantId);
            session.setLandlordId(peerId);
            session.setHouseId(houseId);
            session.setCreatedAt(LocalDateTime.now());
            session.setUpdatedAt(session.getCreatedAt());
            try {
                sessions.insert(session);
                return session;
            } catch (DuplicateKeyException ex) {
                session = find(tenantId, peerId);
            }
        }
        if (!Objects.equals(houseId, session.getHouseId())) {
            session.setHouseId(houseId);
            session.setUpdatedAt(LocalDateTime.now());
            sessions.updateById(session);
        }
        return session;
    }

    /** Messages sent after the last analysis; every message counts before the first one. */
    public long newMessages(Long tenantId, LegalChatSession session) {
        long since = session.getAnalyzedSeq() == null ? 0L : session.getAnalyzedSeq();
        return chat.countAfter(tenantId, session.getLandlordId(), since);
    }

    public void markAnalyzed(Long tenantId, LegalChatSession session) {
        session.setAnalyzedSeq(chat.latestSeq(tenantId, session.getLandlordId()));
        session.setAnalyzedAt(LocalDateTime.now());
        session.setUpdatedAt(session.getAnalyzedAt());
        sessions.updateById(session);
    }

    public List<ChatFile> files(Long tenantId, LegalChatSession session) {
        return chat.fileMessages(tenantId, session.getLandlordId(), 50).stream()
                .map(message -> toChatFile(tenantId, message))
                .flatMap(Optional::stream)
                .toList();
    }

    public List<Contract> rentContracts(Long tenantId, Long landlordId) {
        return rentContracts.selectList(new LambdaQueryWrapper<Contract>()
                .eq(Contract::getTenantId, tenantId).eq(Contract::getLandlordId, landlordId)
                .orderByDesc(Contract::getId).last("LIMIT 20"));
    }

    public ContractVO registerChatOnly(Long tenantId, LegalChatSession session) {
        ParsedBlock block = new ParsedBlock(0, 1, 0, "UNPAGED_TEXT", null, CHAT_ONLY_TEXT, 0, CHAT_ONLY_TEXT.length());
        ParsedDocument parsed = new ParsedDocument(LegalConstants.DOCUMENT_CHAT_ONLY, 1, "UNPAGED_TEXT",
                CHAT_ONLY_TEXT, List.of(block));
        return contracts.registerParsed(tenantId, session.getId(), "legal-chat/" + session.getId(),
                "仅聊天记录", sha256(("chat-only:" + session.getId()).getBytes(StandardCharsets.UTF_8)), parsed);
    }

    public ContractVO registerChatFile(Long tenantId, LegalChatSession session, Long messageId) {
        PrivateMessage message = chat.fileMessage(tenantId, session.getLandlordId(), messageId);
        JsonNode content = parseContent(message.getContent());
        String name = content == null ? "" : content.path("name").asText("");
        String url = content == null ? "" : content.path("url").asText("");
        if (!isContractFile(name) || url.isBlank()) {
            throw new GlobalException("仅支持分析聊天中的 PDF 或 DOCX 文件");
        }
        String objectKey = trustedObjectKey(url);
        byte[] bytes = storage.getObject(objectKey);
        if (bytes == null || bytes.length == 0) {
            throw new GlobalException("文件已过期或无法读取，请让对方重新发送");
        }
        return contracts.registerParsed(tenantId, session.getId(), objectKey, name, sha256(bytes),
                parser.parse(name, bytes));
    }

    /** Registers a platform rent contract under the given evidence conversation ID. */
    public ContractVO registerRentContract(Long tenantId, Contract rent, Long conversationId) {
        if (rent.getPdfKey() != null && !rent.getPdfKey().isBlank()) {
            byte[] bytes = storage.getObject(rent.getPdfKey());
            if (bytes == null || bytes.length == 0) throw new GlobalException("合同文件读取失败");
            return contracts.registerParsed(tenantId, conversationId, rent.getPdfKey(), rent.getContractNo() + ".pdf",
                    sha256(bytes), parser.parse(rent.getContractNo() + ".pdf", bytes));
        }
        // Unsigned contracts are reviewed directly from their server-side terms, without identity documents.
        String text = "租赁合同 " + rent.getContractNo() + "\n房屋地址：" + rent.getHouseAddress()
                + "\n户型面积：" + rent.getHouseLayout() + "\n月租金：" + rent.getRentPrice() + "元"
                + "\n押金：" + rent.getDeposit() + "元\n付款方式：" + rent.getPayType()
                + "\n租期：" + rent.getStartDate() + "至" + rent.getEndDate()
                + "\n补充条款：" + (rent.getTerms() == null ? "无" : rent.getTerms());
        ContractRegisterReqDTO request = new ContractRegisterReqDTO();
        request.setConversationId(conversationId);
        request.setObjectKey("rent-contract/" + rent.getId());
        request.setOriginalFilename(rent.getContractNo() + ".txt");
        request.setExtractedText(text);
        request.setSha256(sha256(text.getBytes(StandardCharsets.UTF_8)));
        return contracts.register(tenantId, request);
    }

    /**
     * Message content is client-supplied JSON, so the URL must point at a file the platform's own upload
     * endpoint stored; otherwise a crafted message could read arbitrary objects from the bucket.
     */
    private String trustedObjectKey(String url) {
        FileInfo info = fileInfos.selectOne(new LambdaQueryWrapper<FileInfo>()
                .eq(FileInfo::getFilePath, url).eq(FileInfo::getFileType, FileType.FILE.code()).last("LIMIT 1"));
        String objectKey = info == null ? null : storage.resolveObjectKey(url);
        String prefix = storageProperties.getFilePath();
        if (objectKey == null || prefix == null || prefix.isBlank()
                || !objectKey.startsWith(prefix.endsWith("/") ? prefix : prefix + "/") || objectKey.contains("..")) {
            throw new GlobalException("文件已过期或无法读取，请让对方重新发送");
        }
        return objectKey;
    }

    private Optional<ChatFile> toChatFile(Long tenantId, PrivateMessage message) {
        JsonNode content = parseContent(message.getContent());
        if (content == null || !isContractFile(content.path("name").asText(""))) return Optional.empty();
        return Optional.of(new ChatFile(String.valueOf(message.getId()), content.path("name").asText(),
                content.path("size").isNumber() ? content.path("size").asLong() : null,
                message.getSendTime() == null ? null : message.getSendTime().getTime(),
                Objects.equals(tenantId, message.getSendId())));
    }

    private JsonNode parseContent(String content) {
        try {
            return content == null ? null : objectMapper.readTree(content);
        } catch (Exception ex) {
            return null;
        }
    }

    private boolean isContractFile(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".pdf") || lower.endsWith(".docx");
    }

    private Long resolveHouse(Long tenantId, Long landlordId) {
        List<Contract> signed = rentContracts(tenantId, landlordId);
        if (!signed.isEmpty() && signed.get(0).getHouseId() != null) return signed.get(0).getHouseId();
        List<House> listed = houses.selectList(new LambdaQueryWrapper<House>()
                .eq(House::getLandlordId, landlordId).eq(House::getDeleted, false).last("LIMIT 2"));
        // Only an unambiguous single listing can stand in for "the house we are talking about".
        return listed.size() == 1 ? listed.get(0).getId() : null;
    }

    private LegalChatSession find(Long tenantId, Long landlordId) {
        return sessions.selectOne(new LambdaQueryWrapper<LegalChatSession>()
                .eq(LegalChatSession::getTenantId, tenantId).eq(LegalChatSession::getLandlordId, landlordId));
    }

    private String sha256(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (java.security.NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
}
