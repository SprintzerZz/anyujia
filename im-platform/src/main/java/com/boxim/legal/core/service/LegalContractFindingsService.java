package com.boxim.legal.core.service;

import com.boxim.legal.core.constants.LegalConstants;
import com.boxim.legal.core.domain.entity.LegalAssessmentJob;
import com.boxim.legal.core.domain.entity.LegalRiskItem;
import com.boxim.legal.core.mapper.LegalAssessmentJobMapper;
import com.boxim.legal.core.mapper.LegalRiskItemMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Latest completed rule-review findings for one contract, used to ground contract-clause questions. */
@Service
@RequiredArgsConstructor
public class LegalContractFindingsService {
    private final LegalAssessmentJobMapper jobMapper;
    private final LegalRiskItemMapper riskMapper;

    public List<LegalRiskItem> latestFindings(Long tenantId, Long contractId, int limit) {
        if (tenantId == null || contractId == null || limit <= 0) {
            return List.of();
        }
        LegalAssessmentJob job = jobMapper.selectOne(new LambdaQueryWrapper<LegalAssessmentJob>()
                .eq(LegalAssessmentJob::getContractId, contractId)
                .eq(LegalAssessmentJob::getTenantId, tenantId)
                .eq(LegalAssessmentJob::getStatus, LegalConstants.JOB_COMPLETED)
                .orderByDesc(LegalAssessmentJob::getCompletedAt)
                .orderByDesc(LegalAssessmentJob::getId)
                .last("LIMIT 1"));
        if (job == null) {
            return List.of();
        }
        return riskMapper.selectList(new LambdaQueryWrapper<LegalRiskItem>()
                .eq(LegalRiskItem::getJobId, job.getId())
                .orderByAsc(LegalRiskItem::getId)
                .last("LIMIT " + limit));
    }
}
