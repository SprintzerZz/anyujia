package com.boxim.legal.core.service;

import java.util.Optional;

/** Rewrites a colloquial question into statute vocabulary so lexical retrieval can match it. */
public interface LegalQueryRewriter {
    LegalQueryRewriter NONE = query -> Optional.empty();

    Optional<String> rewrite(String query);
}
