package com.bx.implatform.service.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bx.imclient.IMClient;
import com.bx.implatform.dto.GroupMessageSyncDTO;
import com.bx.implatform.entity.GroupMember;
import com.bx.implatform.entity.GroupMemberInterval;
import com.bx.implatform.entity.GroupMessage;
import com.bx.implatform.enums.ChatType;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.service.GroupMemberIntervalService;
import com.bx.implatform.service.GroupMemberService;
import com.bx.implatform.service.MessageDeletionService;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.RateLimiter;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.util.TimeIntervalUtil;
import com.bx.implatform.vo.GroupMessageVO;
import com.bx.implatform.vo.MessageSyncVO;
import com.bx.implatform.vo.SeqRangeVO;
import org.apache.commons.lang3.time.DateUtils;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GroupMemberIntervalTest {

    @Mock
    private GroupMemberService groupMemberService;
    @Mock
    private GroupMemberIntervalService intervalService;
    @Mock
    private MessageDeletionService messageDeletionService;
    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private IMClient imClient;
    @Mock
    private SensitiveFilterUtil sensitiveFilterUtil;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private RateLimiter rateLimiter;
    @Mock
    private ReadPositionStore readPositionStore;
    @Mock
    private GroupMessageBatchStore batchStore;

    private GroupMessageServiceImpl groupService;

    @BeforeAll
    static void initMybatis() {
        MybatisConfiguration cfg = new MybatisConfiguration();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(cfg, ""), GroupMessage.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(cfg, ""), GroupMemberInterval.class);
    }

    @BeforeEach
    void setUp() {
        UserSession session = new UserSession();
        session.setUserId(2L);
        session.setTerminal(1);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("session", session);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        GroupMessageServiceImpl raw = new GroupMessageServiceImpl(
                groupMemberService, messageDeletionService, redisTemplate, imClient,
                sensitiveFilterUtil, redissonClient, rateLimiter, readPositionStore, batchStore
        );
        raw.setGroupMemberIntervalService(intervalService);
        groupService = spy(raw);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void mergesOverlappingIntervalsAndClipsExpiredHistory() {
        Date now = new Date();
        Date retentionMin = DateUtils.addDays(now, -60);

        // Fully expired stint [-90d, -70d] -> dropped
        GroupMemberInterval expired = interval(10L, 2L, DateUtils.addDays(now, -90), DateUtils.addDays(now, -70));
        // Partially expired stint [-70d, -40d] -> clipped to [-60d, -40d]
        GroupMemberInterval partial = interval(10L, 2L, DateUtils.addDays(now, -70), DateUtils.addDays(now, -40));
        // Overlapping stint [-45d, -30d] -> merges with partial into [-60d, -30d]
        GroupMemberInterval overlap = interval(10L, 2L, DateUtils.addDays(now, -45), DateUtils.addDays(now, -30));
        // Discontinuous rejoin stint [-10d, null] -> remains separate open interval
        GroupMemberInterval rejoin = interval(10L, 2L, DateUtils.addDays(now, -10), null);

        List<TimeIntervalUtil.TimeInterval> merged =
                TimeIntervalUtil.mergeAndClip(List.of(rejoin, expired, overlap, partial), retentionMin);

        assertEquals(2, merged.size());
        assertEquals(retentionMin, merged.get(0).start());
        assertEquals(DateUtils.addDays(now, -30).getTime() / 1000, merged.get(0).end().getTime() / 1000);
        assertEquals(DateUtils.addDays(now, -10).getTime() / 1000, merged.get(1).start().getTime() / 1000);
        assertNull(merged.get(1).end());

        assertTrue(TimeIntervalUtil.contains(merged, DateUtils.addDays(now, -50)));
        assertFalse(TimeIntervalUtil.contains(merged, DateUtils.addDays(now, -20))); // away gap!
        assertTrue(TimeIntervalUtil.contains(merged, DateUtils.addDays(now, -1)));
        assertNull(TimeIntervalUtil.latestQuit(merged));
    }

    @Test
    void syncMessagesExcludesAwayGapBetweenQuitAndRejoinAndEmitsSkipRanges() {
        Date now = new Date();
        Date tPre = DateUtils.addMinutes(now, -60);
        Date tJoin1 = DateUtils.addMinutes(now, -50);
        Date tQuit1 = DateUtils.addMinutes(now, -35);
        Date tAway1 = DateUtils.addMinutes(now, -30);
        Date tAway2 = DateUtils.addMinutes(now, -25);
        Date tJoin2 = DateUtils.addMinutes(now, -20);
        Date tAfter2 = DateUtils.addMinutes(now, -10);

        GroupMember member = new GroupMember();
        member.setGroupId(100L);
        member.setUserId(2L);
        member.setQuit(false);
        member.setCreatedTime(tJoin2);

        List<GroupMemberInterval> intervals = List.of(
                interval(100L, 2L, tJoin1, tQuit1),
                interval(100L, 2L, tJoin2, null)
        );

        GroupMessage m1Pre = msg(1L, 1L, 100L, tPre);
        GroupMessage m2Stint1 = msg(2L, 2L, 100L, DateUtils.addMinutes(now, -45));
        GroupMessage m3Stint1 = msg(3L, 3L, 100L, DateUtils.addMinutes(now, -40));
        GroupMessage m4Away = msg(4L, 4L, 100L, tAway1);
        GroupMessage m5Away = msg(5L, 5L, 100L, tAway2);
        GroupMessage m6Stint2 = msg(6L, 6L, 100L, tAfter2);
        GroupMessage m7Stint2 = msg(7L, 7L, 100L, DateUtils.addMinutes(now, -5));

        when(groupMemberService.findByGroupAndUserId(100L, 2L)).thenReturn(member);
        when(intervalService.findByGroupAndUserId(100L, 2L)).thenReturn(intervals);
        when(messageDeletionService.findByChatIdAndType(2L, ChatType.GROUP.getCode(), 100L)).thenReturn(List.of());
        when(batchStore.getSeqValue("im:message:group:max_seq:100")).thenReturn(7L);
        when(batchStore.hasPending()).thenReturn(false);
        when(readPositionStore.getGroupReadedMaxId(100L, 2L)).thenReturn(0L);
        when(readPositionStore.getGroupReadPositions(100L)).thenReturn(Map.of());

        // First visible message across merged intervals is seq 2 (skips pre-join seq 1)
        doReturn(m2Stint1).when(groupService).getOne(any(Wrapper.class));
        // Range query [2..7] returns messages across both stints and the away gap
        doReturn(List.of(m2Stint1, m3Stint1, m4Away, m5Away, m6Stint2, m7Stint2))
                .when(groupService).list(any(Wrapper.class));

        GroupMessageSyncDTO dto = new GroupMessageSyncDTO();
        dto.setGroupId(100L);
        dto.setFromSeqNo(1L);
        dto.setIncludeBaseline(true);

        MessageSyncVO<GroupMessageVO> vo = groupService.syncMessages(dto);

        assertTrue(Boolean.TRUE.equals(vo.getConfirmed()));
        assertEquals(2L, vo.getSyncStartSeqNo());
        assertEquals(7L, vo.getServerMaxSeqNo());
        assertEquals(List.of(2L, 3L, 6L, 7L),
                vo.getMessages().stream().map(GroupMessageVO::getSeqNo).collect(Collectors.toList()));
        // Both pre-join seq 1 and away-gap [4, 5] must be confirmed skipRanges!
        List<SeqRangeVO> skips = vo.getSkipRanges();
        assertEquals(2, skips.size());
        assertEquals(1L, skips.get(0).getStart());
        assertEquals(1L, skips.get(0).getEnd());
        assertEquals(4L, skips.get(1).getStart());
        assertEquals(5L, skips.get(1).getEnd());
    }

    private GroupMemberInterval interval(Long groupId, Long userId, Date joinTime, Date quitTime) {
        GroupMemberInterval iv = new GroupMemberInterval();
        iv.setGroupId(groupId);
        iv.setUserId(userId);
        iv.setJoinTime(joinTime);
        iv.setQuitTime(quitTime);
        return iv;
    }

    private GroupMessage msg(Long id, Long seqNo, Long groupId, Date sendTime) {
        GroupMessage m = new GroupMessage();
        m.setId(id);
        m.setLocalId("gloc-" + id);
        m.setSeqNo(seqNo);
        m.setGroupId(groupId);
        m.setSendId(99L);
        m.setSendNickName("u99");
        m.setContent("msg-" + seqNo);
        m.setType(0);
        m.setStatus(MessageStatus.PENDING.code());
        m.setReceipt(false);
        m.setReceiptOk(false);
        m.setSendTime(sendTime);
        return m;
    }
}
