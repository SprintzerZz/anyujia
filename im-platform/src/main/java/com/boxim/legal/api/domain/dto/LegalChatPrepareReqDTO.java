package com.boxim.legal.api.domain.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class LegalChatPrepareReqDTO {
    /** CHAT_ONLY: chat and listing only; CHAT_FILE: a PDF/DOCX sent in the chat; RENT_CONTRACT: a platform contract. */
    @NotBlank
    @Pattern(regexp = "CHAT_ONLY|CHAT_FILE|RENT_CONTRACT")
    private String source;
    private Long messageId;
    private Long rentContractId;
    @Size(max = 64)
    private String requestId;
}
