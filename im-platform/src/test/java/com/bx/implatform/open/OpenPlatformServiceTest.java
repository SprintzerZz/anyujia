package com.bx.implatform.open;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bx.implatform.entity.*;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.*;
import com.bx.implatform.open.config.OpenPlatformProperties;
import com.bx.implatform.open.entity.OpenOAuthClient;
import com.bx.implatform.open.entity.OpenOAuthCode;
import com.bx.implatform.open.entity.OpenOAuthToken;
import com.bx.implatform.open.entity.OpenWebhookOutbox;
import com.bx.implatform.open.mapper.OpenOAuthClientMapper;
import com.bx.implatform.open.mapper.OpenOAuthCodeMapper;
import com.bx.implatform.open.mapper.OpenOAuthTokenMapper;
import com.bx.implatform.open.service.OpenAuthContext;
import com.bx.implatform.open.service.OpenOAuthService;
import com.bx.implatform.open.service.OpenRentEvidenceService;
import com.bx.implatform.open.service.OpenWebhookService;
import com.bx.implatform.service.impl.PrivateMessageBatchStore;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class OpenPlatformServiceTest {

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, OpenOAuthClient.class);
        TableInfoHelper.initTableInfo(assistant, OpenOAuthCode.class);
        TableInfoHelper.initTableInfo(assistant, OpenOAuthToken.class);
        TableInfoHelper.initTableInfo(assistant, OpenWebhookOutbox.class);
    }

    @Test
    void oauthPkceApproveExchangeAndVerifyFlow() {
        OpenOAuthClientMapper clientMapper = mock(OpenOAuthClientMapper.class);
        OpenOAuthCodeMapper codeMapper = mock(OpenOAuthCodeMapper.class);
        OpenOAuthTokenMapper tokenMapper = mock(OpenOAuthTokenMapper.class);

        OpenOAuthClient client = new OpenOAuthClient();
        client.setClientId("personal-agent-mobile");
        client.setClientSecret("dev-secret");
        client.setClientName("Personal Agent");
        client.setRedirectUris("personalagent://oauth/boxim/callback");
        client.setAllowedScopes("rent:contract.read rent:house.read rent:chat.read rent:landlord_credit.read");
        client.setStatus(1);
        when(clientMapper.selectOne(any())).thenReturn(client);

        OpenPlatformProperties props = new OpenPlatformProperties();
        OpenOAuthService service = new OpenOAuthService(clientMapper, codeMapper, tokenMapper, props);

        String verifier = "pkce_verifier_random_string_1234567890";
        String challenge = OpenOAuthService.base64UrlSha256(verifier);

        ArgumentCaptor<OpenOAuthCode> codeCaptor = ArgumentCaptor.forClass(OpenOAuthCode.class);
        Map<String, Object> approved = service.approveAuthorization(
            101L,
            "personal-agent-mobile",
            "personalagent://oauth/boxim/callback",
            "rent:contract.read rent:house.read",
            challenge,
            "S256",
            "st_abc"
        );
        verify(codeMapper).insert(codeCaptor.capture());
        OpenOAuthCode savedCode = codeCaptor.getValue();
        assertEquals(approved.get("code"), savedCode.getCode());
        assertEquals(101L, savedCode.getUserId());

        when(codeMapper.selectById(savedCode.getCode())).thenReturn(savedCode);
        when(codeMapper.update(isNull(), any())).thenReturn(1);

        // Wrong PKCE verifier must fail
        assertThrows(GlobalException.class, () -> service.exchangeToken(
            "authorization_code",
            "personal-agent-mobile",
            "dev-secret",
            savedCode.getCode(),
            "personalagent://oauth/boxim/callback",
            "wrong_verifier",
            null
        ));

        ArgumentCaptor<OpenOAuthToken> tokenCaptor = ArgumentCaptor.forClass(OpenOAuthToken.class);
        Map<String, Object> tokenResp = service.exchangeToken(
            "authorization_code",
            "personal-agent-mobile",
            "dev-secret",
            savedCode.getCode(),
            "personalagent://oauth/boxim/callback",
            verifier,
            null
        );
        verify(tokenMapper).insert(tokenCaptor.capture());
        String rawAccess = (String) tokenResp.get("access_token");
        assertNotNull(rawAccess);
        assertEquals("boxim_u_101", tokenResp.get("external_user_id"));

        OpenOAuthToken storedToken = tokenCaptor.getValue();
        assertNotEquals(rawAccess, storedToken.getAccessTokenHash());
        when(tokenMapper.selectOne(any())).thenReturn(storedToken);

        OpenAuthContext ctx = service.verifyAccessToken(rawAccess);
        assertEquals(101L, ctx.userId());
        assertTrue(ctx.hasScope("rent:contract.read"));
        assertFalse(ctx.hasScope("rent:events.subscribe"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void evidenceBundleEnforcesTenantIsolationAndMasksLandlordPii() {
        UserMapper userMapper = mock(UserMapper.class);
        ContractMapper contractMapper = mock(ContractMapper.class);
        HouseMapper houseMapper = mock(HouseMapper.class);
        LandlordApplyMapper landlordApplyMapper = mock(LandlordApplyMapper.class);
        HouseReportMapper houseReportMapper = mock(HouseReportMapper.class);
        HouseReviewMapper houseReviewMapper = mock(HouseReviewMapper.class);
        AppointmentMapper appointmentMapper = mock(AppointmentMapper.class);
        PrivateMessageMapper privateMessageMapper = mock(PrivateMessageMapper.class);
        MessageDeletionMapper deletionMapper = mock(MessageDeletionMapper.class);
        PrivateMessageBatchStore batchStore = mock(PrivateMessageBatchStore.class);

        Contract contract = new Contract();
        contract.setId(500L);
        contract.setContractNo("ZL202611250001");
        contract.setHouseId(88L);
        contract.setLandlordId(202L);
        contract.setTenantId(101L);
        contract.setHouseAddress("浙江省杭州市西湖区文三路小区");
        contract.setHouseLayout("2室1厅1卫,68平方米");
        contract.setRentPrice(4500);
        contract.setDeposit(9000);
        contract.setPayType("押二付三");
        contract.setStartDate(LocalDate.of(2026, 12, 1));
        contract.setEndDate(LocalDate.of(2027, 11, 30));
        contract.setTerms("提前退租没收全部押金，家电维修全部由租客承担。联系13812345678");
        contract.setLandlordName("王大明");
        contract.setLandlordIdCard("330106198801011234");
        contract.setLandlordPhone("13812345678");
        contract.setStatus(0);
        when(contractMapper.selectById(500L)).thenReturn(contract);

        House house = new House();
        house.setId(88L);
        house.setTitle("西湖区精装两居近地铁");
        house.setCity("杭州");
        house.setDistrict("西湖区");
        house.setPrice(4200);
        house.setPayType("押一付一");
        house.setArea(new BigDecimal("68.00"));
        when(houseMapper.selectById(88L)).thenReturn(house);

        User landlord = new User();
        landlord.setId(202L);
        landlord.setNickName("房东老王");
        landlord.setIsLandlord(true);
        landlord.setIsBanned(false);
        when(userMapper.selectById(202L)).thenReturn(landlord);

        LandlordApply apply = new LandlordApply();
        apply.setUserId(202L);
        apply.setRealName("王大明");
        apply.setIdCardNo("330106198801011234");
        apply.setPhone("13812345678");
        apply.setProofImage("https://minio/private/cert.jpg");
        apply.setStatus(1);
        when(landlordApplyMapper.selectOne(any())).thenReturn(apply);

        HouseReport report = new HouseReport();
        report.setReasonType(2);
        report.setStatus(1);
        when(houseReportMapper.selectList(any())).thenReturn(List.of(report));

        HouseReview review = new HouseReview();
        review.setRating(2);
        review.setTags("克扣押金,回复慢");
        when(houseReviewMapper.selectList(any())).thenReturn(List.of(review));

        // Deleted message 9001 should be filtered out
        MessageDeletion del = new MessageDeletion();
        del.setDeleteType(1);
        del.setMessageId(9001L);
        when(deletionMapper.selectList(any())).thenReturn(List.of(del));

        PrivateMessage keptMsg = new PrivateMessage();
        keptMsg.setId(9002L);
        keptMsg.setSeqNo(2L);
        keptMsg.setSendId(202L);
        keptMsg.setContent("放心，提前15天说好就全额退押金，我电话13812345678");
        keptMsg.setSendTime(new Date());

        PrivateMessage deletedMsg = new PrivateMessage();
        deletedMsg.setId(9001L);
        deletedMsg.setSeqNo(1L);
        deletedMsg.setSendId(101L);
        deletedMsg.setContent("已删消息不应出现");

        when(privateMessageMapper.selectList(any())).thenReturn(List.of(keptMsg, deletedMsg));

        OpenRentEvidenceService service = new OpenRentEvidenceService(
            userMapper, contractMapper, houseMapper, landlordApplyMapper,
            houseReportMapper, houseReviewMapper, appointmentMapper,
            privateMessageMapper, deletionMapper, batchStore
        );

        // Tenant isolation: another user cannot access contract 500
        assertThrows(GlobalException.class, () -> service.getContractEvidenceBundle(999L, 500L, 100));

        Map<String, Object> bundle = service.getContractEvidenceBundle(101L, 500L, 100);
        verify(batchStore).flushConversation(101L, 202L);

        Map<String, Object> credit = (Map<String, Object>) bundle.get("landlordCredit");
        assertEquals("王**", credit.get("maskedName"));
        assertEquals(1L, credit.get("confirmedReports"));
        assertFalse(credit.containsKey("idCardNo"));
        assertFalse(credit.containsKey("phone"));
        assertFalse(credit.containsKey("proofImage"));

        List<Map<String, Object>> chats = (List<Map<String, Object>>) bundle.get("chatMessages");
        assertEquals(1, chats.size());
        String chatText = (String) chats.get(0).get("content");
        assertTrue(chatText.contains("138****5678"));
        assertFalse(chatText.contains("13812345678"));

        // Verify HMAC-SHA256 webhook signature format
        String sig = OpenWebhookService.signHmacSha256(
            "dev-boxim-webhook-secret", "1764000000", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8)
        );
        assertEquals(64, sig.length());
    }

    @Test
    @SuppressWarnings("unchecked")
    void multiHouseLandlordSegmentationIsolatesPromisesAndAggregatesSubLandlordRisk() {
        UserMapper userMapper = mock(UserMapper.class);
        ContractMapper contractMapper = mock(ContractMapper.class);
        HouseMapper houseMapper = mock(HouseMapper.class);
        LandlordApplyMapper landlordApplyMapper = mock(LandlordApplyMapper.class);
        HouseReportMapper houseReportMapper = mock(HouseReportMapper.class);
        HouseReviewMapper houseReviewMapper = mock(HouseReviewMapper.class);
        AppointmentMapper appointmentMapper = mock(AppointmentMapper.class);
        PrivateMessageMapper privateMessageMapper = mock(PrivateMessageMapper.class);
        MessageDeletionMapper deletionMapper = mock(MessageDeletionMapper.class);
        PrivateMessageBatchStore batchStore = mock(PrivateMessageBatchStore.class);

        long baseMs = 1764000000000L;

        // Target contract is for House #88 with professional sub-landlord #202
        Contract contract = new Contract();
        contract.setId(500L);
        contract.setContractNo("ZL202611260001");
        contract.setHouseId(88L);
        contract.setLandlordId(202L);
        contract.setTenantId(101L);
        contract.setHouseAddress("杭州市西湖区文三路 1203室");
        contract.setRentPrice(4500);
        contract.setDeposit(9000);
        contract.setPayType("押二付三");
        contract.setStartDate(LocalDate.of(2026, 12, 1));
        contract.setEndDate(LocalDate.of(2027, 11, 30));
        contract.setTerms("提前退租没收全部押金。");
        contract.setLandlordName("赵老板");
        contract.setStatus(0);
        contract.setCreatedTime(new Date(baseMs + 7200_000L));
        when(contractMapper.selectById(500L)).thenReturn(contract);
        when(contractMapper.selectList(any())).thenReturn(List.of(contract));

        // Landlord owns 4 active/total houses -> triggers suspectedSubLandlord=true
        House h88 = new House();
        h88.setId(88L);
        h88.setTitle("西湖区文三路1203两居");
        h88.setStatus(1);
        House h89 = new House();
        h89.setId(89L);
        h89.setTitle("滨江区江景802一居");
        h89.setStatus(1);
        House h90 = new House();
        h90.setId(90L);
        h90.setTitle("拱墅区地铁口301");
        h90.setStatus(1);
        House h91 = new House();
        h91.setId(91L);
        h91.setTitle("余杭未来科技城505");
        h91.setStatus(3);
        when(houseMapper.selectById(88L)).thenReturn(h88);
        when(houseMapper.selectList(any())).thenReturn(List.of(h88, h89, h90, h91));

        User landlord = new User();
        landlord.setId(202L);
        landlord.setNickName("职业房东老赵");
        landlord.setIsLandlord(true);
        landlord.setIsBanned(false);
        when(userMapper.selectById(202L)).thenReturn(landlord);
        when(houseReportMapper.selectList(any())).thenReturn(List.of());
        when(houseReviewMapper.selectList(any())).thenReturn(List.of());
        when(deletionMapper.selectList(any())).thenReturn(List.of());
        when(appointmentMapper.selectList(any())).thenReturn(List.of());

        // Chronological messages (returned DESC from mapper, reversed internally):
        // seq 1: HOUSE_CARD for House #89 (other house)
        PrivateMessage m1 = new PrivateMessage();
        m1.setId(1L);
        m1.setSeqNo(1L);
        m1.setSendId(101L);
        m1.setType(5);
        m1.setContent("{\"houseId\":89,\"title\":\"滨江区江景802一居\"}");
        m1.setSendTime(new Date(baseMs));

        // seq 2: Landlord promises deposit refund + off-platform pay on House #89 (OTHER_HOUSE)
        PrivateMessage m2 = new PrivateMessage();
        m2.setId(2L);
        m2.setSeqNo(2L);
        m2.setSendId(202L);
        m2.setType(0);
        m2.setContent("802那套随时全额退押金，你先微信直接转2000定金不用走平台");
        m2.setSendTime(new Date(baseMs + 60_000L));

        // seq 3: Explicit ref_house_id=88 message right after House #89 card -> MUST override to MATCHED_TARGET!
        PrivateMessage m3 = new PrivateMessage();
        m3.setId(3L);
        m3.setSeqNo(3L);
        m3.setSendId(202L);
        m3.setType(0);
        m3.setRefHouseId(88L);
        m3.setContent("1203这套家电坏了我修");
        m3.setSendTime(new Date(baseMs + 120_000L));

        // seq 4: HOUSE_CARD for House #88
        PrivateMessage m4 = new PrivateMessage();
        m4.setId(4L);
        m4.setSeqNo(4L);
        m4.setSendId(101L);
        m4.setType(5);
        m4.setContent("{\"houseId\":88,\"title\":\"西湖区文三路1203两居\"}");
        m4.setSendTime(new Date(baseMs + 180_000L));

        // seq 5: Landlord message inside House #88 card segment -> MATCHED_TARGET (CARD_ANCHOR)
        PrivateMessage m5 = new PrivateMessage();
        m5.setId(5L);
        m5.setSeqNo(5L);
        m5.setSendId(202L);
        m5.setType(0);
        m5.setContent("放心，提前15天说好就全额退押金");
        m5.setSendTime(new Date(baseMs + 240_000L));

        // seq 6: 30 hours later (exceeds 24h idle reset) with no card and no ref_house_id -> AMBIGUOUS!
        PrivateMessage m6 = new PrivateMessage();
        m6.setId(6L);
        m6.setSeqNo(6L);
        m6.setSendId(202L);
        m6.setType(0);
        m6.setContent("押金不退是不可能的，你放心");
        m6.setSendTime(new Date(baseMs + 30L * 3600 * 1000));

        // Mapper returns DESC order by seqNo
        when(privateMessageMapper.selectList(any())).thenReturn(List.of(m6, m5, m4, m3, m2, m1));

        OpenRentEvidenceService service = new OpenRentEvidenceService(
            userMapper, contractMapper, houseMapper, landlordApplyMapper,
            houseReportMapper, houseReviewMapper, appointmentMapper,
            privateMessageMapper, deletionMapper, batchStore
        );

        Map<String, Object> bundle = service.getContractEvidenceBundle(101L, 500L, 100);

        // 1. Sub-landlord scale signal aggregated without leaking other house addresses
        Map<String, Object> credit = (Map<String, Object>) bundle.get("landlordCredit");
        assertEquals(4, credit.get("totalHouseCount"));
        assertEquals(3L, credit.get("activeHouseCount"));
        assertEquals(true, credit.get("suspectedSubLandlord"));

        // 2. Chat messages: m2 (House #89) excluded; m3 (REF_HOUSE_ID), m5 (CARD_ANCHOR), m6 (AMBIGUOUS) kept!
        List<Map<String, Object>> chats = (List<Map<String, Object>>) bundle.get("chatMessages");
        assertEquals(3, chats.size());
        assertEquals(3L, chats.get(0).get("messageId"));
        assertEquals("MATCHED_TARGET", chats.get(0).get("attribution"));
        assertEquals("REF_HOUSE_ID", chats.get(0).get("attributionSource"));

        assertEquals(5L, chats.get(1).get("messageId"));
        assertEquals("MATCHED_TARGET", chats.get(1).get("attribution"));
        assertEquals("CARD_ANCHOR", chats.get(1).get("attributionSource"));

        assertEquals(6L, chats.get(2).get("messageId"));
        assertEquals("AMBIGUOUS", chats.get(2).get("attribution"));
        assertFalse(((List<?>) chats.get(2).get("contextMessages")).isEmpty());

        // 3. Cross-house person-level off-platform transfer fraud signal preserved from m2!
        List<Map<String, Object>> crossSignals = (List<Map<String, Object>>) bundle.get("crossHouseSignals");
        assertEquals(1, crossSignals.size());
        assertEquals("OFF_PLATFORM_PAYMENT", crossSignals.get(0).get("signalType"));
        assertEquals(89L, crossSignals.get(0).get("attributedHouseId"));

        // 4. Attribution diagnostics summary
        Map<String, Object> attrSummary = (Map<String, Object>) bundle.get("chatAttribution");
        assertEquals(true, attrSummary.get("multiHouseContext"));
        assertEquals(2, attrSummary.get("matchedCount"));
        assertEquals(1, attrSummary.get("ambiguousCount"));
        assertEquals(1, attrSummary.get("excludedOtherHouseCount"));
    }
}
