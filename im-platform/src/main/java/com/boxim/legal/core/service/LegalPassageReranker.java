package com.boxim.legal.core.service;

import com.boxim.legal.core.domain.model.LawPassage;
import java.util.List;
import java.util.Optional;

/** Orders retrieved candidates by relevance; empty means "keep the lexical order". */
public interface LegalPassageReranker {
    LegalPassageReranker NONE = (query, candidates) -> Optional.empty();

    /** Returns zero-based candidate indexes, most relevant first; omitted candidates keep their lexical order after them. */
    Optional<List<Integer>> rerank(String query, List<LawPassage> candidates);
}
