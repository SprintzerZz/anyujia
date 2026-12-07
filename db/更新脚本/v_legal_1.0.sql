-- Legal Agent tables. Apply ONCE to the existing box-im database before enabling legal.enabled.
-- V8__legal_agent_mvp.sql
CREATE TABLE IF NOT EXISTS `legal_contract`
(
    `id`                bigint       NOT NULL,
    `tenant_id`         bigint       NOT NULL,
    `conversation_id`   bigint       NOT NULL,
    `object_key`        varchar(512) NOT NULL,
    `original_filename` varchar(255) NOT NULL,
    `sha256`            char(64)     NOT NULL,
    `extracted_text`    longtext     NOT NULL,
    `status`            tinyint      NOT NULL DEFAULT 1,
    `created_at`        datetime(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`        datetime(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_legal_contract_content` (`tenant_id`, `conversation_id`, `sha256`),
    KEY `idx_legal_contract_conversation` (`conversation_id`, `tenant_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Tenant-private rental contract metadata and extracted text';

CREATE TABLE IF NOT EXISTS `legal_assessment_job`
(
    `id`            bigint       NOT NULL,
    `request_id`    varchar(64)  NOT NULL,
    `contract_id`   bigint       NOT NULL,
    `tenant_id`     bigint       NOT NULL,
    `status`        varchar(16)  NOT NULL,
    `summary`       varchar(1000)         DEFAULT NULL,
    `error_message` varchar(500)          DEFAULT NULL,
    `created_at`    datetime(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`    datetime(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    `completed_at`  datetime(3)           DEFAULT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_legal_job_request` (`tenant_id`, `request_id`),
    KEY `idx_legal_job_contract` (`contract_id`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Idempotent legal assessment jobs';

CREATE TABLE IF NOT EXISTS `legal_risk_item`
(
    `id`             bigint        NOT NULL,
    `job_id`         bigint        NOT NULL,
    `risk_code`      varchar(64)   NOT NULL,
    `risk_level`     varchar(16)   NOT NULL,
    `title`          varchar(255)  NOT NULL,
    `conclusion`     varchar(1000) NOT NULL,
    `evidence_quote` varchar(2000)          DEFAULT NULL,
    `legal_basis`    varchar(500)  NOT NULL,
    `suggestion`     varchar(1000) NOT NULL,
    `confidence`     int           NOT NULL,
    `ai_enhanced`    tinyint(1)    NOT NULL DEFAULT 0,
    `created_at`     datetime(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_legal_risk_job_code` (`job_id`, `risk_code`),
    KEY `idx_legal_risk_job` (`job_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Structured legal risk findings';

CREATE TABLE IF NOT EXISTS `legal_evidence_ref`
(
    `id`            bigint        NOT NULL,
    `risk_item_id`  bigint        NOT NULL,
    `evidence_type` varchar(16)   NOT NULL COMMENT 'CONTRACT, CHAT, LAW',
    `source_id`     varchar(128)           DEFAULT NULL,
    `page_number`   int                    DEFAULT NULL,
    `clause_number` varchar(64)            DEFAULT NULL,
    `quote_text`    varchar(2000)          DEFAULT NULL,
    `source_url`    varchar(1000)          DEFAULT NULL,
    `created_at`    datetime(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_legal_evidence_risk` (`risk_item_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Traceable contract, chat and law evidence';

-- V9__legal_evidence_and_rag.sql
ALTER TABLE `legal_contract`
    ADD COLUMN `document_type` varchar(16) NOT NULL DEFAULT 'TEXT' AFTER `extracted_text`,
    ADD COLUMN `page_count` int DEFAULT NULL AFTER `document_type`,
    ADD COLUMN `locator_precision` varchar(32) NOT NULL DEFAULT 'UNPAGED_TEXT' AFTER `page_count`;

ALTER TABLE `legal_assessment_job`
    ADD COLUMN `region_code` varchar(32) NOT NULL DEFAULT 'GLOBAL' AFTER `tenant_id`,
    ADD COLUMN `as_of_date` date NOT NULL AFTER `region_code`;

ALTER TABLE `legal_evidence_ref`
    ADD COLUMN `paragraph_index` int DEFAULT NULL AFTER `page_number`,
    ADD COLUMN `locator_precision` varchar(32) DEFAULT NULL AFTER `clause_number`;

CREATE TABLE IF NOT EXISTS `legal_document_block`
(
    `id`                bigint       NOT NULL,
    `contract_id`       bigint       NOT NULL,
    `block_index`       int          NOT NULL,
    `page_number`       int                   DEFAULT NULL,
    `paragraph_index`   int                   DEFAULT NULL,
    `locator_precision` varchar(32)  NOT NULL,
    `heading`           varchar(255)          DEFAULT NULL,
    `block_text`        mediumtext   NOT NULL,
    `char_start`        int          NOT NULL,
    `char_end`          int          NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_legal_block_contract_index` (`contract_id`, `block_index`),
    KEY `idx_legal_block_contract_page` (`contract_id`, `page_number`, `paragraph_index`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Parsed contract blocks with stable evidence locators';

CREATE TABLE IF NOT EXISTS `legal_source`
(
    `id`             bigint        NOT NULL,
    `title`          varchar(255)  NOT NULL,
    `issuer`         varchar(255)  NOT NULL,
    `region_code`    varchar(32)   NOT NULL,
    `effective_from` date          NOT NULL,
    `effective_to`   date                   DEFAULT NULL,
    `source_url`     varchar(1000) NOT NULL,
    `content_hash`   char(64)      NOT NULL,
    `status`         tinyint       NOT NULL DEFAULT 1,
    `created_at`     datetime(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`     datetime(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_legal_source_hash` (`content_hash`),
    KEY `idx_legal_source_scope` (`region_code`, `status`, `effective_from`, `effective_to`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Versioned authoritative legal sources';

CREATE TABLE IF NOT EXISTS `legal_source_chunk`
(
    `id`             bigint      NOT NULL,
    `source_id`      bigint      NOT NULL,
    `chunk_index`    int         NOT NULL,
    `article_number` varchar(64)          DEFAULT NULL,
    `chunk_text`     mediumtext  NOT NULL,
    `embedding_json` json                 DEFAULT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_legal_chunk_source_index` (`source_id`, `chunk_index`),
    KEY `idx_legal_chunk_source` (`source_id`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Article-aware law chunks with optional embeddings';

-- V11__legal_assessment_trace.sql
CREATE TABLE IF NOT EXISTS `legal_trace_event`
(
    `id`              bigint       NOT NULL,
    `job_id`          bigint       NOT NULL,
    `stage`           varchar(64)  NOT NULL,
    `status`          varchar(16)  NOT NULL COMMENT 'RUNNING, SUCCESS, FAILED',
    `started_at`      datetime(3)  NOT NULL,
    `ended_at`        datetime(3)           DEFAULT NULL,
    `duration_millis` bigint                DEFAULT NULL,
    `details_json`    json                  DEFAULT NULL,
    `created_at`      datetime(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_legal_trace_job_stage` (`job_id`, `stage`, `started_at`),
    KEY `idx_legal_trace_job_status` (`job_id`, `status`, `started_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Append-only legal assessment runtime trace events';

-- V12__legal_product_evidence_type.sql
ALTER TABLE `legal_evidence_ref`
    MODIFY COLUMN `evidence_type` varchar(16) NOT NULL COMMENT 'CONTRACT, CHAT, PRODUCT, LAW';

-- V13__legal_context_snapshot.sql
CREATE TABLE IF NOT EXISTS `legal_assessment_context_snapshot`
(
    `id`                   bigint       NOT NULL,
    `job_id`               bigint       NOT NULL,
    `contract_id`          bigint       NOT NULL,
    `conversation_id`      bigint                DEFAULT NULL,
    `tenant_id`            bigint       NOT NULL,
    `region_code`          varchar(32)           DEFAULT NULL,
    `as_of_date`           date                  DEFAULT NULL,
    `contract_hash`        char(64)              DEFAULT NULL,
    `contract_block_count` int          NOT NULL DEFAULT 0,
    `chat_hash`            char(64)              DEFAULT NULL,
    `chat_message_count`   int          NOT NULL DEFAULT 0,
    `chat_message_limit`   int          NOT NULL DEFAULT 0,
    `product_hash`         char(64)              DEFAULT NULL,
    `house_publish_id`     bigint                DEFAULT NULL,
    `retrieval_hash`       char(64)              DEFAULT NULL,
    `retrieval_query_count` int          NOT NULL DEFAULT 0,
    `law_passage_count`    int          NOT NULL DEFAULT 0,
    `context_hash`         char(64)     NOT NULL,
    `created_at`           datetime(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_legal_context_snapshot_job` (`job_id`),
    KEY `idx_legal_context_snapshot_contract` (`contract_id`, `created_at`),
    KEY `idx_legal_context_snapshot_conversation` (`conversation_id`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Legal assessment bounded context snapshot metadata';

-- V17__legal_agent_conversation.sql
CREATE TABLE IF NOT EXISTS `legal_agent_conversation`
(
    `id`                       bigint      NOT NULL,
    `tenant_id`                bigint      NOT NULL,
    `chat_conversation_id`     bigint      NOT NULL,
    `landlord_conversation_id` bigint      NOT NULL,
    `contract_id`              bigint      NOT NULL,
    `assessment_job_id`        bigint               DEFAULT NULL,
    `status`                   tinyint     NOT NULL DEFAULT 1,
    `created_at`               datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`               datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_legal_agent_conversation` (`chat_conversation_id`),
    KEY `idx_legal_agent_tenant` (`tenant_id`, `chat_conversation_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Legal agent conversation grounding bindings';

-- V27__legal_assessment_lease_and_trace_archive.sql
ALTER TABLE `legal_assessment_job`
    ADD COLUMN `attempt_count` int NOT NULL DEFAULT 0 AFTER `status`,
    ADD COLUMN `lease_owner` varchar(64) DEFAULT NULL AFTER `attempt_count`,
    ADD COLUMN `lease_until` datetime(3) DEFAULT NULL AFTER `lease_owner`,
    ADD COLUMN `next_run_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) AFTER `lease_until`,
    ADD KEY `idx_legal_job_dispatch` (`status`, `next_run_at`, `lease_until`, `id`);

CREATE TABLE IF NOT EXISTS `legal_trace_event_archive`
(
    `id`              bigint       NOT NULL,
    `job_id`          bigint       NOT NULL,
    `stage`           varchar(64)  NOT NULL,
    `status`          varchar(16)  NOT NULL,
    `started_at`      datetime(3)  NOT NULL,
    `ended_at`        datetime(3)  DEFAULT NULL,
    `duration_millis` bigint        DEFAULT NULL,
    `details_json`    json         DEFAULT NULL,
    `created_at`      datetime(3)  NOT NULL,
    `archived_at`     datetime(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_legal_trace_archive_job` (`job_id`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Archived legal assessment trace events';

-- V28__legal_agent_task.sql
CREATE TABLE IF NOT EXISTS legal_agent_task (
    id BIGINT NOT NULL,
    request_id VARCHAR(64) NOT NULL,
    tenant_id BIGINT NOT NULL,
    chat_conversation_id BIGINT NOT NULL,
    query_text VARCHAR(4000) NOT NULL,
    region_code VARCHAR(32) NOT NULL DEFAULT 'GLOBAL',
    as_of_date DATE NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    lease_owner VARCHAR(64) DEFAULT NULL,
    lease_until DATETIME(3) DEFAULT NULL,
    answer_json JSON DEFAULT NULL,
    error_message VARCHAR(1000) DEFAULT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    completed_at DATETIME(3) DEFAULT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_legal_agent_task_request (tenant_id, request_id),
    KEY idx_legal_agent_task_dispatch (status, lease_until, id),
    KEY idx_legal_agent_task_conversation (tenant_id, chat_conversation_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
COMMENT='Persistent asynchronous Legal Agent question tasks';

-- V29__legal_agent_task_outbox.sql
CREATE TABLE IF NOT EXISTS legal_agent_task_outbox (
    id BIGINT NOT NULL,
    task_id BIGINT NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    payload VARCHAR(2000) NOT NULL,
    status TINYINT NOT NULL DEFAULT 0,
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    claim_token VARCHAR(64) DEFAULT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_legal_agent_outbox_event (task_id, event_type),
    KEY idx_legal_agent_outbox_pending (status, next_retry_at, id),
    KEY idx_legal_agent_outbox_claim (status, updated_at, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
COMMENT='Reliable Legal Agent task delivery outbox';

-- V30__legal_agent_task_event.sql
CREATE TABLE IF NOT EXISTS legal_agent_task_event (
    id BIGINT NOT NULL,
    task_id BIGINT NOT NULL,
    tenant_id BIGINT NOT NULL,
    event_type VARCHAR(32) NOT NULL,
    payload JSON NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_legal_agent_event_replay (tenant_id, task_id, id),
    KEY idx_legal_agent_event_retention (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci
COMMENT='Durable Legal Agent task events for SSE replay';

-- V31__legal_agent_event_compensation.sql
ALTER TABLE legal_agent_task_event
    ADD COLUMN redis_published TINYINT NOT NULL DEFAULT 0 COMMENT '是否已发布到Redis Stream';

CREATE INDEX idx_legal_agent_event_publish
    ON legal_agent_task_event (redis_published, id);

-- V32__legal_agent_context_version.sql
ALTER TABLE legal_agent_task
    ADD COLUMN context_hash CHAR(64) DEFAULT NULL COMMENT 'Grounding context SHA-256 fingerprint' AFTER answer_json,
    ADD COLUMN context_status VARCHAR(16) DEFAULT NULL COMMENT 'FIRST, UNCHANGED, CHANGED, UNKNOWN' AFTER context_hash;

ALTER TABLE legal_agent_task
    ADD KEY idx_legal_agent_task_context (tenant_id, chat_conversation_id, context_hash);

-- V33__legal_agent_context_conflict.sql
ALTER TABLE legal_agent_task
    ADD COLUMN context_conflict TINYINT(1) NOT NULL DEFAULT 0
    COMMENT 'Whether grounding changed while the answer was generated' AFTER context_status;

-- V34__legal_agent_chat_delivery.sql
ALTER TABLE legal_agent_task
    ADD COLUMN chat_delivery_state TINYINT NOT NULL DEFAULT 0
        COMMENT '0 pending, 1 claimed, 2 delivered' AFTER context_conflict,
    ADD COLUMN chat_delivery_claimed_at DATETIME(3) DEFAULT NULL
        AFTER chat_delivery_state,
    ADD KEY idx_legal_agent_chat_delivery (status, chat_delivery_state, id);

-- V35__legal_agent_evidence_manifest.sql
ALTER TABLE legal_agent_task
    ADD COLUMN evidence_manifest_json JSON DEFAULT NULL
        COMMENT 'Source ids and versions used to generate the answer' AFTER context_conflict;

-- V36__legal_agent_stage_checkpoint.sql
CREATE TABLE IF NOT EXISTS legal_agent_stage_checkpoint (
    id BIGINT NOT NULL,
    task_id BIGINT NOT NULL,
    stage VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    input_fingerprint VARCHAR(64) DEFAULT NULL,
    output_json JSON DEFAULT NULL,
    error_message VARCHAR(1000) DEFAULT NULL,
    started_at DATETIME(3) DEFAULT NULL,
    completed_at DATETIME(3) DEFAULT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_legal_agent_stage_checkpoint (task_id, stage),
    KEY idx_legal_agent_stage_status (status, updated_at),
    KEY idx_legal_agent_stage_task (task_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Recoverable Legal Agent stage checkpoints';

ALTER TABLE legal_source
    ADD KEY idx_legal_source_version_scope (title, region_code, status, effective_from, effective_to);

-- V37__legal_agent_memory_review_support.sql
CREATE TABLE IF NOT EXISTS legal_agent_memory_snapshot (
    id BIGINT NOT NULL,
    tenant_id BIGINT NOT NULL,
    chat_conversation_id BIGINT NOT NULL,
    snapshot_version BIGINT NOT NULL DEFAULT 1,
    summary TEXT NOT NULL,
    facts_json JSON DEFAULT NULL,
    context_hash CHAR(64) DEFAULT NULL,
    last_message_at DATETIME(3) DEFAULT NULL,
    expires_at DATETIME(3) DEFAULT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_legal_agent_memory_scope (tenant_id, chat_conversation_id),
    KEY idx_legal_agent_memory_expiry (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Persistent long-term memory snapshots for Legal Agent';

CREATE TABLE IF NOT EXISTS legal_agent_review (
    id BIGINT NOT NULL,
    task_id BIGINT NOT NULL,
    tenant_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    reason VARCHAR(512) DEFAULT NULL,
    support_score DECIMAL(8,4) DEFAULT NULL,
    reviewer_id BIGINT DEFAULT NULL,
    reviewer_comment VARCHAR(1000) DEFAULT NULL,
    answer_json JSON DEFAULT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    reviewed_at DATETIME(3) DEFAULT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_legal_agent_review_task (task_id),
    KEY idx_legal_agent_review_queue (tenant_id, status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Human review gate for low-supported Legal Agent conclusions';

ALTER TABLE legal_agent_task
    ADD COLUMN review_required TINYINT(1) NOT NULL DEFAULT 0 COMMENT 'Whether human review is required' AFTER context_conflict;

-- V38__legal_agent_replay_review_lease.sql
ALTER TABLE legal_agent_task
    ADD COLUMN replay_from_stage VARCHAR(64) DEFAULT NULL COMMENT 'Checkpoint stage from which this task is replayed' AFTER review_required;

ALTER TABLE legal_agent_review
    ADD COLUMN attempt_count INT NOT NULL DEFAULT 0 AFTER answer_json,
    ADD COLUMN lease_owner VARCHAR(128) DEFAULT NULL AFTER attempt_count,
    ADD COLUMN lease_until DATETIME(3) DEFAULT NULL AFTER lease_owner,
    ADD KEY idx_legal_agent_review_lease (status, lease_until, created_at);

-- Box IM tenant-private reply delivery. Stable request IDs make retries idempotent.
CREATE TABLE IF NOT EXISTS legal_agent_reply (
    id bigint NOT NULL AUTO_INCREMENT,
    tenant_id bigint NOT NULL,
    conversation_id bigint NOT NULL,
    request_id varchar(64) NOT NULL,
    content longtext NOT NULL,
    created_at datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_legal_reply_request (tenant_id, conversation_id, request_id),
    KEY idx_legal_reply_conversation (tenant_id, conversation_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
