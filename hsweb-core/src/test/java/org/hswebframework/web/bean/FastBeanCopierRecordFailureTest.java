package org.hswebframework.web.bean;

import org.hswebframework.web.exception.BusinessException;
import org.junit.Test;

import java.io.IOException;
import java.util.Map;

import static org.junit.Assert.*;

public class FastBeanCopierRecordFailureTest {
    private static final BusinessException FAILURE = new BusinessException.NoStackTrace("invalid-value", "invalid_value", 422);
    private static final LinkageError FATAL = new LinkageError("fatal-constructor");
    private static final IOException CHECKED = new IOException("checked-getter");

    public record Value(int value) { }
    public record Validated(int value) {
        public Validated { if (value < 0) throw FAILURE; }
    }
    public record Fatal(boolean fail) {
        public Fatal { if (fail) throw FATAL; }
    }
    public static class BusinessGetter {
        public int getValue() { throw FAILURE; }
    }
    public static class FatalGetter {
        public int getValue() { throw FATAL; }
    }
    public static class CheckedGetter {
        public int getValue() throws IOException { throw CHECKED; }
    }

    @Test
    public void preservesBusinessExceptionsFromGetters() {
        assertSame(FAILURE, assertThrows(BusinessException.class,
            () -> FastBeanCopier.copy(new BusinessGetter(), Value.class)));
    }

    @Test
    public void preservesBusinessExceptionsFromComponentConversion() {
        Converter converter = new Converter() {
            public <T> T convert(Object source, Class<T> type, Class[] generics) { throw FAILURE; }
        };
        assertSame(FAILURE, assertThrows(BusinessException.class,
            () -> FastBeanCopier.copy(Map.of("value", "invalid"), new Value(0), converter)));
    }

    @Test
    public void preservesBusinessExceptionsFromCanonicalConstructors() {
        assertSame(FAILURE, assertThrows(BusinessException.class,
            () -> FastBeanCopier.copy(Map.of("value", -1), Validated.class)));
    }

    @Test
    public void preservesErrorsFromGettersAndCanonicalConstructors() {
        assertSame(FATAL, assertThrows(LinkageError.class,
            () -> FastBeanCopier.copy(new FatalGetter(), Value.class)));
        assertSame(FATAL, assertThrows(LinkageError.class,
            () -> FastBeanCopier.copy(Map.of("fail", true), Fatal.class)));
    }

    @Test
    public void keepsCheckedGetterFailuresWrappedWithTheirCause() {
        UnsupportedOperationException failure = assertThrows(UnsupportedOperationException.class,
            () -> FastBeanCopier.copy(new CheckedGetter(), Value.class));
        assertSame(CHECKED, failure.getCause());
    }
}
