package com.bx.implatform.open.service;

import java.util.Set;

public record OpenAuthContext(Long userId, String clientId, Set<String> scopes) {
    public boolean hasScope(String scope) {
        return scopes != null && scopes.contains(scope);
    }
}
