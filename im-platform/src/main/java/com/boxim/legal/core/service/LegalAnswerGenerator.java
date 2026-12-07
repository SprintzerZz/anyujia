package com.boxim.legal.core.service;

import com.boxim.legal.core.domain.model.LawPassage;
import com.boxim.legal.core.domain.model.LegalAnswerGeneration;
import java.util.List;

public interface LegalAnswerGenerator {
    LegalAnswerGeneration generate(String query, List<LawPassage> passages);

    default LegalAnswerGeneration generateGrounded(String query, List<LawPassage> passages,
                                                   String groundingContext) {
        return generate(query, passages);
    }
}
