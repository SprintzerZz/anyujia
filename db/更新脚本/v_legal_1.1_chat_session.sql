-- Legal assistant opened from a private chat window, without requiring a platform rent contract.
-- Session IDs are snowflake IDs and share the evidence conversation ID space with rent_contract.id (AUTO_INCREMENT).
CREATE TABLE IF NOT EXISTS legal_chat_session (
    id           bigint      NOT NULL,
    tenant_id    bigint      NOT NULL,
    landlord_id  bigint      NOT NULL,
    house_id     bigint               DEFAULT NULL,
    contract_id  bigint               DEFAULT NULL COMMENT 'legal_contract selected in the assistant panel',
    source_key   varchar(64)          DEFAULT NULL COMMENT 'CHAT_ONLY | CHAT_FILE:{messageId} | RENT_CONTRACT:{id}',
    analyzed_seq bigint               DEFAULT NULL COMMENT 'last private message seq covered by an assessment',
    analyzed_at  datetime(3)          DEFAULT NULL,
    created_at   datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at   datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_legal_chat_session (tenant_id, landlord_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Legal assistant sessions keyed by private chat peer';
