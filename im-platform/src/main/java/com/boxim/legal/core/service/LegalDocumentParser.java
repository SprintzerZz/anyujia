package com.boxim.legal.core.service;

import com.boxim.legal.core.domain.model.ParsedDocument;

public interface LegalDocumentParser {
    boolean supports(String filename, byte[] content);

    ParsedDocument parse(byte[] content);
}
