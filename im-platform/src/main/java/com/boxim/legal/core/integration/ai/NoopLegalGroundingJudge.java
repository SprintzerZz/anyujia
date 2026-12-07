package com.boxim.legal.core.integration.ai;

import com.boxim.legal.core.service.LegalGroundingJudge;
import java.util.List;
import java.util.Optional;

public class NoopLegalGroundingJudge implements LegalGroundingJudge {
    @Override
    public Optional<List<Verdict>> judge(List<String> conclusions, List<String> evidences) {
        return Optional.empty();
    }

    @Override
    public boolean isAvailable() {
        return false;
    }
}
