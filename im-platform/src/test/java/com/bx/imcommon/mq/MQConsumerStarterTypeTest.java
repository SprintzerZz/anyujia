package com.bx.imcommon.mq;

import com.bx.imcommon.model.IMRecvInfo;
import com.bx.imcommon.model.IMSendResult;
import org.junit.jupiter.api.Test;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MQConsumerStarterTypeTest {

    abstract static class Base<T> extends MQConsumer<T> {
    }

    static class Indirect extends Base<IMRecvInfo> {
    }

    static class Direct extends MQConsumer<IMSendResult<String>> {
    }

    @Test
    void resolvesPayloadThroughIntermediateGenericBase() {
        assertEquals(IMRecvInfo.class, MQConsumerStarter.payloadType(Indirect.class));
    }

    @Test
    void keepsNestedGenericsForDirectSubclass() {
        Type type = MQConsumerStarter.payloadType(Direct.class);
        assertTrue(type instanceof ParameterizedType);
        assertEquals(IMSendResult.class, ((ParameterizedType) type).getRawType());
    }
}
