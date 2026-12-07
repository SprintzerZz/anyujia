package com.boxim.legal.core.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.boxim.legal.core.config.LegalDocumentProperties;
import com.boxim.legal.support.exception.ServiceException;
import java.util.List;
import org.junit.jupiter.api.Test;

class LegalDocumentParsingServiceTest {
    @Test
    void rejectsUnknownFileSignature() {
        LegalDocumentParsingService service = new LegalDocumentParsingService(List.of(), new LegalDocumentProperties());

        assertThatThrownBy(() -> service.parse("contract.pdf", "not-a-pdf".getBytes()))
                .isInstanceOf(ServiceException.class);
    }

    @Test
    void enforcesConfiguredByteLimitBeforeParsing() {
        LegalDocumentProperties limits = new LegalDocumentProperties();
        limits.setMaxBytes(4);
        LegalDocumentParsingService service = new LegalDocumentParsingService(List.of(), limits);

        assertThatThrownBy(() -> service.parse("contract.pdf", new byte[5]))
                .isInstanceOf(ServiceException.class);
    }
}
