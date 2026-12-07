package com.boxim.legal.core.constants;

public final class LegalConstants {
    public static final int USER_TYPE_TENANT = 1;
    public static final int CONTRACT_READY = 1;
    public static final String JOB_PENDING = "PENDING";
    public static final String JOB_RUNNING = "RUNNING";
    public static final String JOB_COMPLETED = "COMPLETED";
    public static final String JOB_FAILED = "FAILED";
    /** Placeholder contract for a chat-only review: there is no written contract to compare against. */
    public static final String DOCUMENT_CHAT_ONLY = "CHAT_ONLY";

    private LegalConstants() {
    }
}
