package com.boxim.legal.api.feign;

import com.boxim.legal.api.domain.dto.AssessmentStartReqDTO;
import com.boxim.legal.api.domain.dto.ContractRegisterReqDTO;
import com.boxim.legal.api.domain.dto.LegalSourceIngestReqDTO;
import com.boxim.legal.api.domain.dto.LegalSearchReqDTO;
import com.boxim.legal.api.domain.dto.LegalAnswerReqDTO;
import com.boxim.legal.api.domain.vo.AssessmentJobVO;
import com.boxim.legal.api.domain.vo.ContractVO;
import com.boxim.legal.api.domain.vo.EmbeddingBackfillVO;
import com.boxim.legal.api.domain.vo.LegalSourceVO;
import com.boxim.legal.api.domain.vo.LegalSearchVO;
import com.boxim.legal.api.domain.vo.LegalAnswerVO;
import com.boxim.legal.support.domain.ApiResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;

public interface LegalEndpoints {
    @PostMapping("/contracts")
    ApiResult<ContractVO> registerContract(@RequestAttribute("userId") Long userId,
                                           @RequestAttribute("userType") Integer userType,
                                           @RequestAttribute("userFrom") String userFrom,
                                           @RequestBody ContractRegisterReqDTO request);

    @PostMapping("/assessments")
    ApiResult<AssessmentJobVO> startAssessment(@RequestAttribute("userId") Long userId,
                                               @RequestAttribute("userType") Integer userType,
                                               @RequestAttribute("userFrom") String userFrom,
                                               @RequestBody AssessmentStartReqDTO request);

    @GetMapping("/assessments/{jobId}")
    ApiResult<AssessmentJobVO> getAssessment(@RequestAttribute("userId") Long userId,
                                             @RequestAttribute("userType") Integer userType,
                                             @RequestAttribute("userFrom") String userFrom,
                                             @PathVariable("jobId") Long jobId);

    @PostMapping("/knowledge/sources")
    ApiResult<LegalSourceVO> ingestLegalSource(@RequestAttribute("userFrom") String userFrom,
                                               @RequestBody LegalSourceIngestReqDTO request);

    @PostMapping("/knowledge/embeddings/backfill")
    ApiResult<EmbeddingBackfillVO> backfillEmbeddings(@RequestAttribute("userFrom") String userFrom,
                                                       @RequestParam(value = "limit", defaultValue = "100")
                                                       Integer limit);

    @PostMapping("/knowledge/search")
    ApiResult<LegalSearchVO> searchKnowledge(@RequestAttribute("userFrom") String userFrom,
                                             @RequestBody LegalSearchReqDTO request);

    @PostMapping("/knowledge/answer")
    ApiResult<LegalAnswerVO> answerKnowledge(@RequestAttribute("userFrom") String userFrom,
                                             @RequestBody LegalAnswerReqDTO request);
}
