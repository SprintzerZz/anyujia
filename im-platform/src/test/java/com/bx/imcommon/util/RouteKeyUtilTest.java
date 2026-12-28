package com.bx.imcommon.util;

import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMBatchPrivateMessage;
import com.bx.imcommon.model.IMGroupMessage;
import com.bx.imcommon.model.IMPrivateMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RouteKeyUtilTest {

    @Test
    void privateRouteKey_normalizesSymmetricOrderWithUnderscore() {
        assertEquals("p:101_202", RouteKeyUtil.privateRouteKey(101L, 202L));
        assertEquals("p:101_202", RouteKeyUtil.privateRouteKey(202L, 101L));
        assertEquals("p:101_202", RouteKeyUtil.privateRouteKeyFromConvKey("101_202"));
        assertEquals("p:101_202", RouteKeyUtil.privateRouteKeyFromConvKey("p:101_202"));
        assertEquals("u:101", RouteKeyUtil.privateRouteKey(101L, null));
        assertNull(RouteKeyUtil.privateRouteKey(null, null));
    }

    @Test
    void groupRouteKey_formatsWithPrefix() {
        assertEquals("g:9001", RouteKeyUtil.groupRouteKey(9001L));
        assertNull(RouteKeyUtil.groupRouteKey(null));
    }

    @Test
    void validCodes_excludesUnknownTerminalAndModelsUseValidCodes() {
        List<Integer> valid = IMTerminalType.validCodes();
        assertFalse(valid.contains(IMTerminalType.UNKNOW.code()));
        assertTrue(valid.contains(IMTerminalType.WEB.code()));
        assertTrue(valid.contains(IMTerminalType.APP.code()));
        assertTrue(valid.contains(IMTerminalType.PC.code()));

        assertEquals(valid, new IMPrivateMessage<>().getRecvTerminals());
        assertEquals(valid, new IMBatchPrivateMessage<>().getRecvTerminals());
        assertEquals(valid, new IMGroupMessage<>().getRecvTerminals());
    }
}
