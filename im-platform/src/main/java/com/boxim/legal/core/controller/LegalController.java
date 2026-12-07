package com.boxim.legal.core.controller;

import com.boxim.legal.api.domain.dto.AssessmentStartReqDTO;
import com.boxim.legal.api.domain.dto.ContractRegisterReqDTO;
import com.boxim.legal.api.domain.vo.AssessmentJobVO;
import com.boxim.legal.api.domain.vo.ContractVO;
import com.boxim.legal.api.domain.vo.EmbeddingBackfillVO;
import com.boxim.legal.api.feign.LegalEndpoints;
import com.boxim.legal.core.constants.LegalConstants;
import com.boxim.legal.core.service.LegalAssessmentService;
import com.boxim.legal.core.service.LegalContractService;
import com.boxim.legal.core.service.LegalDocumentIngestionService;
import com.boxim.legal.core.service.LegalKnowledgeService;
import com.boxim.legal.core.service.LegalKnowledgeSearchService;
import com.boxim.legal.core.service.LegalAnswerService;
import com.boxim.legal.core.service.LegalAgentConversationService;
import com.boxim.legal.core.service.LegalAgentService;
import com.boxim.legal.core.service.LegalAgentTaskService;
import com.boxim.legal.core.service.LegalAgentTaskEventService;
import com.boxim.legal.core.service.LegalAgentEventSubscriptionService;
import com.boxim.legal.core.service.LegalAgentMetrics;
import com.boxim.legal.core.service.LegalAgentReviewService;
import com.boxim.legal.core.domain.entity.LegalAgentTaskEvent;
import com.boxim.legal.support.domain.ApiResult;
import com.boxim.legal.support.domain.ResultCode;
import com.boxim.legal.support.exception.ServiceException;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.multipart.MultipartFile;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Autowired;
import com.boxim.legal.api.domain.dto.LegalSourceIngestReqDTO;
import com.boxim.legal.api.domain.vo.LegalSourceVO;
import com.boxim.legal.api.domain.dto.LegalSearchReqDTO;
import com.boxim.legal.api.domain.vo.LegalSearchVO;
import com.boxim.legal.api.domain.dto.LegalAnswerReqDTO;
import com.boxim.legal.api.domain.dto.LegalAgentAnswerReqDTO;
import com.boxim.legal.api.domain.dto.LegalAgentTaskSubmitReqDTO;
import com.boxim.legal.api.domain.dto.LegalAgentBindReqDTO;
import com.boxim.legal.api.domain.dto.LegalAgentReviewReqDTO;
import com.boxim.legal.api.domain.vo.LegalAnswerVO;
import com.boxim.legal.api.domain.vo.LegalAgentAnswerVO;
import com.boxim.legal.api.domain.vo.LegalAgentTaskVO;
import com.boxim.legal.api.domain.vo.LegalAgentReviewVO;

@RestController
@RequestMapping("/legal")
public class LegalController implements LegalEndpoints {
    private final LegalContractService contractService;
    private final LegalAssessmentService assessmentService;
    private final LegalDocumentIngestionService ingestionService;
    private final LegalKnowledgeService knowledgeService;
    private final LegalKnowledgeSearchService knowledgeSearchService;
    private final LegalAnswerService legalAnswerService;
    private final LegalAgentService legalAgentService;
    private final LegalAgentConversationService legalAgentConversationService;
    private final LegalAgentTaskService legalAgentTaskService;
    private final LegalAgentTaskEventService legalAgentTaskEventService;
    private final LegalAgentEventSubscriptionService legalAgentEventSubscriptionService;
    private final LegalAgentReviewService legalAgentReviewService;
    @Qualifier("legalSseScheduler")
    @Autowired
    private ScheduledExecutorService sseScheduler;
    @Qualifier("legalSseConnectionLimiter")
    @Autowired
    private Semaphore sseConnectionLimiter;
    @Qualifier("legalAgentSubmitLimiter")
    @Autowired
    private Semaphore agentSubmitLimiter;
    @Qualifier("legalSseWriterExecutor")
    @Autowired
    private Executor sseWriterExecutor;
    @Autowired
    private LegalAgentMetrics sseMetrics;

    @Autowired
    public LegalController(LegalContractService contractService, LegalAssessmentService assessmentService,
                           LegalDocumentIngestionService ingestionService, LegalKnowledgeService knowledgeService,
                           LegalKnowledgeSearchService knowledgeSearchService, LegalAnswerService legalAnswerService,
                           LegalAgentService legalAgentService,
                           LegalAgentConversationService legalAgentConversationService,
                           LegalAgentTaskService legalAgentTaskService,
                           LegalAgentTaskEventService legalAgentTaskEventService,
                           LegalAgentEventSubscriptionService legalAgentEventSubscriptionService,
                           LegalAgentReviewService legalAgentReviewService) {
        this.contractService = contractService;
        this.assessmentService = assessmentService;
        this.ingestionService = ingestionService;
        this.knowledgeService = knowledgeService;
        this.knowledgeSearchService = knowledgeSearchService;
        this.legalAnswerService = legalAnswerService;
        this.legalAgentService = legalAgentService;
        this.legalAgentConversationService = legalAgentConversationService;
        this.legalAgentTaskService = legalAgentTaskService;
        this.legalAgentTaskEventService = legalAgentTaskEventService;
        this.legalAgentEventSubscriptionService = legalAgentEventSubscriptionService;
        this.legalAgentReviewService = legalAgentReviewService;
    }

    public LegalController(LegalContractService contractService, LegalAssessmentService assessmentService,
                           LegalDocumentIngestionService ingestionService, LegalKnowledgeService knowledgeService,
                           LegalKnowledgeSearchService knowledgeSearchService, LegalAnswerService legalAnswerService,
                           LegalAgentService legalAgentService,
                           LegalAgentConversationService legalAgentConversationService,
                           LegalAgentTaskService legalAgentTaskService,
                           LegalAgentTaskEventService legalAgentTaskEventService,
                           LegalAgentEventSubscriptionService legalAgentEventSubscriptionService) {
        this(contractService, assessmentService, ingestionService, knowledgeService, knowledgeSearchService,
                legalAnswerService, legalAgentService, legalAgentConversationService, legalAgentTaskService,
                legalAgentTaskEventService, legalAgentEventSubscriptionService, null);
    }

    @PostMapping("/contracts/upload")
    public ApiResult<ContractVO> uploadContract(@RequestAttribute("userId") Long userId,
                                                @RequestAttribute("userType") Integer userType,
                                                @RequestAttribute("userFrom") String userFrom,
                                                @RequestParam("conversationId") Long conversationId,
                                                @RequestParam("file") MultipartFile file) {
        requireTenant(userType, userFrom);
        return ApiResult.success(ingestionService.ingest(userId, conversationId, file));
    }

    @Override
    public ApiResult<ContractVO> registerContract(Long userId, Integer userType, String userFrom,
                                                  @RequestBody @Valid ContractRegisterReqDTO request) {
        requireTenant(userType, userFrom);
        return ApiResult.success(contractService.register(userId, request));
    }

    @Override
    public ApiResult<AssessmentJobVO> startAssessment(Long userId, Integer userType, String userFrom,
                                                      @RequestBody @Valid AssessmentStartReqDTO request) {
        requireTenant(userType, userFrom);
        return ApiResult.success(assessmentService.start(userId, request));
    }

    @Override
    public ApiResult<AssessmentJobVO> getAssessment(Long userId, Integer userType, String userFrom, Long jobId) {
        requireTenant(userType, userFrom);
        return ApiResult.success(assessmentService.get(userId, jobId));
    }

    @GetMapping(value = "/assessments/{jobId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamAssessment(@RequestAttribute("userId") Long userId,
                                       @RequestAttribute("userType") Integer userType,
                                       @RequestAttribute("userFrom") String userFrom,
                                       @PathVariable("jobId") Long jobId) {
        requireTenant(userType, userFrom);
        if (!sseConnectionLimiter.tryAcquire()) {
            throw new ServiceException("法律助手实时连接数已达上限，请稍后重试",
                    ResultCode.ERROR.getCode());
        }
        SseEmitter emitter = new SseEmitter(120_000L);
        scheduleAssessmentStream(emitter, userId, jobId);
        return emitter;
    }

    @PostMapping("/agent/tasks")
    public ApiResult<LegalAgentTaskVO> submitAgentTask(@RequestAttribute("userId") Long userId,
                                                       @RequestAttribute("userType") Integer userType,
                                                       @RequestAttribute("userFrom") String userFrom,
                                                       @RequestBody @Valid LegalAgentTaskSubmitReqDTO request) {
        requireTenant(userType, userFrom);
        if (!agentSubmitLimiter.tryAcquire()) {
            sseMetrics.recordSubmitRejected();
            throw new ServiceException("法律助手入队繁忙，请稍后重试", ResultCode.ERROR.getCode());
        }
        long started = System.nanoTime();
        try {
            var binding = legalAgentConversationService.findByChatConversationId(request.getChatConversationId());
            if (binding == null || !userId.equals(binding.getTenantId())) {
                throw new ServiceException("法律助手会话不存在或无权访问", ResultCode.TOKEN_CHECK_FAILED.getCode());
            }
            return ApiResult.success(legalAgentTaskService.submit(userId, request));
        } finally {
            agentSubmitLimiter.release();
            sseMetrics.recordSubmitStage("controller", System.nanoTime() - started);
        }
    }

    @GetMapping("/agent/tasks/{taskId}")
    public ApiResult<LegalAgentTaskVO> getAgentTask(@RequestAttribute("userId") Long userId,
                                                    @RequestAttribute("userType") Integer userType,
                                                    @RequestAttribute("userFrom") String userFrom,
                                                    @PathVariable("taskId") Long taskId) {
        requireTenant(userType, userFrom);
        return ApiResult.success(legalAgentTaskService.get(userId, taskId));
    }

    @PostMapping("/agent/tasks/{taskId}/replay")
    public ApiResult<Void> replayAgentTask(@RequestAttribute("userId") Long userId,
                                           @RequestAttribute("userType") Integer userType,
                                           @RequestAttribute("userFrom") String userFrom,
                                           @RequestParam(value = "stage", required = false) String stage,
                                           @PathVariable("taskId") Long taskId) {
        requireTenant(userType, userFrom);
        legalAgentTaskService.replay(userId, taskId, stage);
        return ApiResult.success();
    }

    @PostMapping("/agent/tasks/{taskId}/review/approve")
    public ApiResult<Void> approveAgentReview(@RequestAttribute("userId") Long reviewerId,
                                              @RequestAttribute("userFrom") String userFrom,
                                              @PathVariable("taskId") Long taskId,
                                              @RequestBody @Valid LegalAgentReviewReqDTO request) {
        requireInternal(userFrom);
        legalAgentReviewService.approve(taskId, reviewerId, request.getComment());
        return ApiResult.success();
    }

    @PostMapping("/agent/reviews/claim")
    public ApiResult<LegalAgentReviewVO> claimAgentReview(@RequestAttribute("userId") Long reviewerId,
                                                         @RequestAttribute("userFrom") String userFrom) {
        requireInternal(userFrom);
        return ApiResult.success(legalAgentReviewService.claimNext(reviewerId)
                .map(review -> {
                    LegalAgentReviewVO result = new LegalAgentReviewVO();
                    result.setReviewId(review.getId());
                    result.setTaskId(review.getTaskId());
                    result.setStatus(review.getStatus());
                    result.setReason(review.getReason());
                    result.setSupportScore(review.getSupportScore());
                    result.setAttemptCount(review.getAttemptCount());
                    result.setLeaseOwner(review.getLeaseOwner());
                    result.setLeaseUntil(review.getLeaseUntil());
                    result.setAnswerJson(review.getAnswerJson());
                    return result;
                }).orElse(null));
    }

    @PostMapping("/agent/tasks/{taskId}/review/reject")
    public ApiResult<Void> rejectAgentReview(@RequestAttribute("userId") Long reviewerId,
                                             @RequestAttribute("userFrom") String userFrom,
                                             @PathVariable("taskId") Long taskId,
                                             @RequestBody @Valid LegalAgentReviewReqDTO request) {
        requireInternal(userFrom);
        legalAgentReviewService.reject(taskId, reviewerId, request.getComment());
        return ApiResult.success();
    }

    @GetMapping(value = "/agent/tasks/{taskId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamAgentTask(@RequestAttribute("userId") Long userId,
                                      @RequestAttribute("userType") Integer userType,
                                      @RequestAttribute("userFrom") String userFrom,
                                      @RequestHeader(value = "Last-Event-ID", required = false) Long lastEventId,
                                      @PathVariable("taskId") Long taskId) {
        requireTenant(userType, userFrom);
        legalAgentTaskService.get(userId, taskId);
        if (!sseConnectionLimiter.tryAcquire()) {
            throw new ServiceException("法律助手实时连接数已达上限，请稍后重试", ResultCode.ERROR.getCode());
        }
        SseEmitter emitter = new SseEmitter(120_000L);
        AtomicBoolean released = new AtomicBoolean();
        AtomicReference<ScheduledFuture<?>> heartbeatRef = new AtomicReference<>();
        AtomicReference<AutoCloseable> subscriptionRef = new AtomicReference<>();
        AtomicLong cursor = new AtomicLong(lastEventId == null ? 0L : lastEventId);
        AtomicBoolean flushScheduled = new AtomicBoolean();
        ArrayBlockingQueue<Long> wakeupQueue = new ArrayBlockingQueue<>(100);
        Runnable cleanup = () -> {
            if (released.compareAndSet(false, true)) {
                ScheduledFuture<?> heartbeat = heartbeatRef.get();
                if (heartbeat != null) {
                    heartbeat.cancel(false);
                }
                AutoCloseable subscription = subscriptionRef.get();
                if (subscription != null) {
                    try {
                        subscription.close();
                    } catch (Exception ignored) {
                        // cleanup must remain idempotent even if Redis subscription is already closed
                    }
                }
                sseConnectionLimiter.release();
            }
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(ex -> cleanup.run());
        try {
            // 先刷新响应头并确认连接已建立，事件重放和心跳随后异步执行。
            emitter.send(SseEmitter.event().name("connected").data("ok"));
        } catch (java.io.IOException ex) {
            cleanup.run();
            emitter.completeWithError(ex);
            return emitter;
        }
        AtomicReference<Runnable> scheduleFlushRef = new AtomicReference<>();
        Runnable flush = () -> {
            long writeStartedAt = System.nanoTime();
            try {
                if (released.get()) {
                    return;
                }
                wakeupQueue.clear();
                var events = legalAgentTaskEventService.after(userId, taskId, cursor.get(), 50);
                for (LegalAgentTaskEvent event : events) {
                    emitter.send(SseEmitter.event().id(String.valueOf(event.getId()))
                            .name(event.getEventType()).data(event.getPayload()));
                    cursor.set(event.getId());
                    if ("result".equals(event.getEventType()) || "failed".equals(event.getEventType())) {
                        cleanup.run();
                        emitter.complete();
                        return;
                    }
                }
            } catch (RuntimeException | java.io.IOException ex) {
                cleanup.run();
                emitter.completeWithError(ex);
            } finally {
                sseMetrics.recordSseWrite(System.nanoTime() - writeStartedAt);
                flushScheduled.set(false);
                if (!wakeupQueue.isEmpty() && !released.get()) {
                    scheduleFlushRef.get().run();
                }
            }
        };
        Runnable scheduleFlush = () -> {
            if (flushScheduled.compareAndSet(false, true)) {
                try {
                    sseWriterExecutor.execute(flush);
                } catch (RejectedExecutionException ex) {
                    sseMetrics.recordSseWriterRejected();
                    cleanup.run();
                    emitter.completeWithError(ex);
                }
            }
        };
        scheduleFlushRef.set(scheduleFlush);
        subscriptionRef.set(legalAgentEventSubscriptionService.subscribe(taskId, message -> {
            String eventId = message.getValue().get("eventId");
            long wakeupId = eventId == null ? 0L : Long.parseLong(eventId);
            if (!wakeupQueue.offer(wakeupId)) {
                wakeupQueue.clear();
                wakeupQueue.offer(wakeupId);
                sseMetrics.recordSseQueueOverflow();
            }
            scheduleFlush.run();
        }));
        wakeupQueue.offer(cursor.get());
        scheduleFlush.run();
        heartbeatRef.set(sseScheduler.scheduleWithFixedDelay(() -> {
            try {
                if (!released.get()) {
                    emitter.send(SseEmitter.event().name("heartbeat").data("ok"));
                }
            } catch (java.io.IOException ex) {
                cleanup.run();
                emitter.completeWithError(ex);
            }
        }, 15L, 15L, TimeUnit.SECONDS));
        return emitter;
    }

    private void scheduleAssessmentStream(SseEmitter emitter, Long userId, Long jobId) {
        AtomicBoolean released = new AtomicBoolean();
        AtomicReference<ScheduledFuture<?>> futureRef = new AtomicReference<>();
        Runnable cleanup = () -> {
            if (released.compareAndSet(false, true)) {
                ScheduledFuture<?> future = futureRef.get();
                if (future != null) {
                    future.cancel(false);
                }
                sseConnectionLimiter.release();
            }
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> {
            cleanup.run();
            emitter.complete();
        });
        emitter.onError(ex -> cleanup.run());

        ScheduledFuture<?> future = sseScheduler.scheduleWithFixedDelay(() -> {
            try {
                AssessmentJobVO job = assessmentService.get(userId, jobId);
                emitter.send(SseEmitter.event().name("assessment").data(job));
                if (LegalConstants.JOB_COMPLETED.equals(job.getStatus())
                        || LegalConstants.JOB_FAILED.equals(job.getStatus())) {
                    cleanup.run();
                    emitter.complete();
                }
            } catch (RuntimeException ex) {
                cleanup.run();
                emitter.completeWithError(ex);
            } catch (java.io.IOException ex) {
                cleanup.run();
                emitter.completeWithError(ex);
            }
        }, 0L, 500L, TimeUnit.MILLISECONDS);
        futureRef.set(future);
    }

    @Override
    public ApiResult<LegalSourceVO> ingestLegalSource(String userFrom,
                                                      @RequestBody @Valid LegalSourceIngestReqDTO request) {
        if (!"sys".equals(userFrom) && !"service".equals(userFrom)) {
            throw new ServiceException("仅内部管理端可以维护法规库", ResultCode.TOKEN_CHECK_FAILED.getCode());
        }
        return ApiResult.success(knowledgeService.ingest(request));
    }

    @Override
    public ApiResult<EmbeddingBackfillVO> backfillEmbeddings(String userFrom, Integer limit) {
        if (!"sys".equals(userFrom) && !"service".equals(userFrom)) {
            throw new ServiceException("仅内部管理端可以维护法规库", ResultCode.TOKEN_CHECK_FAILED.getCode());
        }
        return ApiResult.success(knowledgeService.backfillEmbeddings(limit));
    }

    @Override
    public ApiResult<LegalSearchVO> searchKnowledge(String userFrom,
                                                    @RequestBody @Valid LegalSearchReqDTO request) {
        requireInternal(userFrom);
        return ApiResult.success(knowledgeSearchService.search(request));
    }

    @Override
    public ApiResult<LegalAnswerVO> answerKnowledge(String userFrom,
                                                    @RequestBody @Valid LegalAnswerReqDTO request) {
        requireInternal(userFrom);
        return ApiResult.success(legalAnswerService.answer(request));
    }

    @PostMapping("/agent/answer")
    public ApiResult<LegalAgentAnswerVO> answerAgent(@RequestAttribute("userId") Long userId,
                                                     @RequestAttribute("userType") Integer userType,
                                                     @RequestAttribute("userFrom") String userFrom,
                                                     @RequestBody @Valid LegalAgentAnswerReqDTO request) {
        requireTenant(userType, userFrom);
        LegalAgentAnswerVO answer = legalAgentService.answer(userId, request);
        legalAgentService.publishAnswer(userId, request, answer);
        return ApiResult.success(answer);
    }

    @PostMapping("/agent/bind")
    public ApiResult<Void> bindAgent(@RequestAttribute("userFrom") String userFrom,
                                     @RequestBody @Valid LegalAgentBindReqDTO request) {
        requireInternal(userFrom);
        legalAgentConversationService.bind(request);
        return ApiResult.success();
    }

    private void requireInternal(String userFrom) {
        if (!"sys".equals(userFrom) && !"service".equals(userFrom)) {
            throw new ServiceException("仅内部服务可以检索法规知识库", ResultCode.TOKEN_CHECK_FAILED.getCode());
        }
    }

    private void requireTenant(Integer userType, String userFrom) {
        if ((!"app".equals(userFrom) && !"sys".equals(userFrom)) || !Integer.valueOf(LegalConstants.USER_TYPE_TENANT).equals(userType)) {
            throw new ServiceException("仅租客可以使用合同风险评估", ResultCode.TOKEN_CHECK_FAILED.getCode());
        }
    }
}
