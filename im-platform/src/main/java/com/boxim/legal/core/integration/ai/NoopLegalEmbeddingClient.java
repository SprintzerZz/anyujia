package com.boxim.legal.core.integration.ai;

import com.boxim.legal.core.service.LegalEmbeddingClient;
import java.util.Optional;

public class NoopLegalEmbeddingClient implements LegalEmbeddingClient {
    @Override
    public Optional<double[]> embed(String text) {
        return Optional.empty();
    }
}
