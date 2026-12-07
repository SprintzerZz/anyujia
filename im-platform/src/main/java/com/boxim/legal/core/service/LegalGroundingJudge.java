package com.boxim.legal.core.service;

import java.util.List;
import java.util.Optional;

/** Judges, in one call, whether each answer conclusion is backed by the cited statute passages. */
public interface LegalGroundingJudge {
    /**
     * @return one verdict per conclusion in input order, or empty when the judge could not answer
     *         and the caller must fall back to the lexical baseline.
     */
    Optional<List<Verdict>> judge(List<String> conclusions, List<String> evidences);

    boolean isAvailable();

    enum Label { SUPPORTED, PARTIAL, UNSUPPORTED, CONTRADICTED }

    /** citationIndexes are 1-based positions in the evidences list. */
    record Verdict(Label label, List<Integer> citationIndexes, String reason) {
    }
}
