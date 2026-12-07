package com.boxim.legal.core.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/** A tenant's legal-assistant view of one private chat; its ID is used as the evidence conversation ID. */
@Data
@TableName("legal_chat_session")
public class LegalChatSession {
    @TableId(value = "id", type = IdType.ASSIGN_ID)
    private Long id;
    private Long tenantId;
    private Long landlordId;
    private Long houseId;
    /** legal_contract currently selected in the assistant panel. */
    private Long contractId;
    /** Panel selection that produced contractId, e.g. CHAT_ONLY, CHAT_FILE:{messageId}, RENT_CONTRACT:{id}. */
    private String sourceKey;
    private Long analyzedSeq;
    private LocalDateTime analyzedAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
