package com.boxim.legal.integration;

import com.bx.implatform.config.LegalIntegrationConfig;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.RentRoleChecker;
import com.bx.implatform.exception.GlobalException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BoxLegalIdentityTest {
    static class Registry extends InterceptorRegistry {
        List<Object> values() { return getInterceptors(); }
    }
    private final RentRoleChecker roles = mock(RentRoleChecker.class);
    private HandlerInterceptor interceptor() {
        Registry registry = new Registry();
        new LegalIntegrationConfig(roles).addInterceptors(registry);
        return ((org.springframework.web.servlet.handler.MappedInterceptor) registry.values().get(0)).getInterceptor();
    }

    @Test
    void forgedIdentityAndAdminHeadersAreIgnored() throws Exception {
        var request = new MockHttpServletRequest();
        request.addHeader("userId", "999"); request.addHeader("userFrom", "sys");
        UserSession session = new UserSession(); session.setUserId(10L); request.setAttribute("session", session);
        interceptor().preHandle(request, new MockHttpServletResponse(), new Object());
        assertThat(request.getAttribute("userId")).isEqualTo(10L);
        assertThat(request.getAttribute("userFrom")).isEqualTo("app");
    }

    @Test
    void adminAuthorityComesFromDatabase() throws Exception {
        var request = new MockHttpServletRequest();
        UserSession session = new UserSession(); session.setUserId(10L); request.setAttribute("session", session);
        when(roles.isAdmin(10L)).thenReturn(true);
        interceptor().preHandle(request, new MockHttpServletResponse(), new Object());
        assertThat(request.getAttribute("userFrom")).isEqualTo("sys");
    }

    @Test
    void identityHeadersCannotReplaceLogin() {
        var request = new MockHttpServletRequest(); request.addHeader("userId", "10");
        assertThatThrownBy(() -> interceptor().preHandle(request, new MockHttpServletResponse(), new Object()))
                .isInstanceOf(GlobalException.class);
        verifyNoInteractions(roles);
    }
}
