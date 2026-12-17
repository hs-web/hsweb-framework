package org.hswebframework.web.crud.events.expr;

import org.hswebframework.ezorm.core.ValueCodec;
import org.hswebframework.ezorm.rdb.codec.BooleanValueCodec;
import org.hswebframework.ezorm.rdb.codec.EnumValueCodec;
import org.hswebframework.ezorm.rdb.mapping.DefaultEntityColumnMapping;
import org.hswebframework.ezorm.rdb.mapping.EntityColumnMapping;
import org.hswebframework.ezorm.rdb.metadata.RDBColumnMetadata;
import org.hswebframework.ezorm.rdb.metadata.RDBTableMetadata;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.NativeSql;
import org.hswebframework.ezorm.rdb.supports.h2.H2SchemaMetadata;
import org.junit.Test;
import reactor.function.Function3;

import java.sql.JDBCType;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class JSqlParserSqlExpressionInvokerTest {

    private final JSqlParserSqlExpressionInvoker invoker = new JSqlParserSqlExpressionInvoker();
    private final RDBTableMetadata table =
        new H2SchemaMetadata("PUBLIC").newTable("events");
    private final DefaultEntityColumnMapping mapping = new DefaultEntityColumnMapping(table, Object.class);
    private final Map<String, Object> row = new HashMap<>();
    private static final Object UNKNOWN = new Object();

    private Object evaluate(String sql, Object... args) {
        return invoker.invokeOrDefault(NativeSql.of(sql, args), mapping, row, UNKNOWN);
    }

    private enum State {fail, success}

    @Test
    public void retryCaseUsesColumnEncodingAndReturnsSqlNull() {
        var column = new RDBColumnMetadata();
        column.setName("parse_status");
        column.setAlias("parseStatus");
        column.setValueCodec(new EnumValueCodec(State.class));
        table.addColumn(column);
        mapping.addMapping("parse_status", "parseStatus");
        row.put("parseStatus", State.fail);
        row.put("parseStartTime", 123L);
        String sql = "case when parse_status = ? then parse_start_time else null end";
        assertEquals(123L, evaluate(sql, "fail"));
        row.put("parseStatus", State.success);
        assertNull(evaluate(sql, "fail"));
        assertSame(UNKNOWN, evaluate(sql));
        assertSame(UNKNOWN, evaluate("case when missing is null then 0 end"));
    }

    @Test
    public void booleanConditionsUseTheCurrentColumnStorageAndPreserveNull() {
        var column = new RDBColumnMetadata();
        column.setName("enabled_flag");
        column.setAlias("active");
        column.setValueCodec(new BooleanValueCodec(JDBCType.INTEGER));
        table.addColumn(column);
        mapping.addMapping("enabled_flag", "active");
        String sql = "case when enabled_flag = ? then 'yes' else 'no' end";
        row.put("active", true);
        assertEquals("yes", evaluate(sql, 1));
        assertEquals("yes", evaluate("case ENABLED_FLAG when 1 then 'yes' end"));
        row.put("active", false);
        assertEquals("no", evaluate(sql, 1));
        assertEquals("1", evaluate("coalesce(enabled_flag, 0) + 1").toString());
        row.put("enabled_flag", null);
        assertEquals(true, evaluate("enabled_flag is null"));
        row.put("enabled_flag", true);
        column.setValueCodec(new BooleanValueCodec(JDBCType.BOOLEAN));
        assertEquals("yes", evaluate(sql, true));
        row.clear();
        assertSame(UNKNOWN, evaluate(sql, true));
    }

    @Test
    public void directScalarsDoNotInvokeCustomWriteCodecs() {
        var column = new RDBColumnMetadata();
        column.setName("flag");
        column.setValueCodec(new ValueCodec<>() {
            public Object encode(Object value) { throw new AssertionError("write codec"); }
            public Object decode(Object value) { return value; }
        });
        table.addColumn(column);
        for (Object value : new Object[]{true, 1, "one"}) {
            row.put("flag", value);
            assertEquals(true, evaluate("flag = ?", value));
        }
    }

    @Test
    public void shortCircuitPreservesParameterPositionsAndDoesNotCaptureValues() {
        var calls = new AtomicInteger();
        var evaluator = new JSqlParserSqlExpressionInvoker() {
            @Override
            protected Function3<EntityColumnMapping, Object[], Map<String, Object>, Object> compile(String sql) {
                calls.incrementAndGet();
                return super.compile(sql);
            }
        };
        String sql = "case code when ? then '?' when ? then coalesce(?, 1/0) else ? end";
        assertEquals("?", evaluator.invoke(NativeSql.of(sql, 1, 2, 3, 4), mapping, Map.of("code", 1)));
        assertEquals(7, evaluator.invoke(NativeSql.of(sql, 1, 2, 7, 4), mapping, Map.of("code", 2L)));
        assertEquals(8, evaluator.invoke(NativeSql.of(sql, 1, 2, 7, 8), mapping, Map.of("code", 3)));
        assertEquals(1, calls.get());
        assertEquals("?", evaluate("coalesce('?', ?)", 9));
        assertEquals("it's", evaluate("'it''s'"));
    }

    @Test
    public void sharedTemplateDoesNotCaptureTheFirstMappingOrArguments() {
        var other = new DefaultEntityColumnMapping(table, Object.class);
        mapping.addMapping("code", "leftValue");
        other.addMapping("code", "rightValue");
        String sql = "case when code = ? then ? else null end";
        var values = Map.<String, Object>of("leftValue", "left", "rightValue", "right");
        assertEquals(0, invoker.invoke(NativeSql.of(sql, "left", 0), mapping, values));
        java.util.stream.IntStream.range(1, 101).parallel().forEach(i -> {
            boolean left = i % 2 == 0;
            assertEquals(i, invoker.invoke(NativeSql.of(sql, left ? "left" : "right", i),
                                           left ? mapping : other, values));
        });
    }

    @Test
    public void handlesUnknownConditionsAndNestedBranches() {
        row.put("x", null);
        assertNull(evaluate("case x when null then 1 end"));
        assertNull(evaluate("not (x = 0)"));
        assertEquals(false, evaluate("x = 0 and 2 < 1"));
        assertEquals(true, evaluate("x = 0 or 2 > 1"));
        assertNull(evaluate("x = 0 or 2 < 1"));
        assertEquals("yes", evaluate("case when x is not null then 1/0 when x is null then " +
            "case when ? >= 1 and ? <> 0 then 'yes' end end", 1, 2));
        assertNull(evaluate("nullif(?, ?)", 1, 1.0));
        assertEquals("fallback", evaluate("ifnull(x, 'fallback')"));
    }

    @Test
    public void commonScalarFunctionsFollowSqlPositionsAndNulls() {
        assertEquals("bcd", evaluate("substring('abcdef', 2, 3)"));
        assertEquals("中😀", evaluate("substring('a中😀b' from 2 for 2)"));
        assertEquals(3, evaluate("char_length('a中😀')"));
        assertEquals("aB", evaluate("concat(lower('A'), upper(trim(' b ')))"));
        assertEquals("old", evaluate("replace('new','new','old')"));
        assertNull(evaluate("upper(null)"));
        assertNull(evaluate("trim(null)"));
        assertEquals("18.63", evaluate("round(abs(-18.625),2)").toString());
        assertEquals("-1", evaluate("ceil(-1.2)").toString());
        assertEquals("-2", evaluate("floor(-1.2)").toString());
        assertEquals("3", evaluate("(2 * 4 - 2) / 2").toString());
    }

    @Test
    public void remainderAndReplacementFollowSqlSemantics() {
        row.put("age", 7);
        assertEquals("1", evaluate("age % ?", 3).toString());
        assertEquals("-1", evaluate("mod(-age, ?)", 3).toString());
        assertEquals("1.25", evaluate("mod(7.25, 3)").toString());
        assertEquals(1.5d, evaluate("mod(?, 3)", 7.5d));
        assertSame(UNKNOWN, evaluate("age % 0"));
        assertSame(UNKNOWN, evaluate("mod(?, 0)", 7d));
        assertNull(evaluate("mod(age, null)"));
        assertEquals("abc", evaluate("replace('abc', ?, 'X')", ""));
        assertEquals("ac", evaluate("replace('abc', 'b', '')"));
        assertNull(evaluate("replace('abc', '', null)"));
    }

    @Test
    public void divideOnlyReturnsExactPortableResults() {
        String sql = "amount / ?";
        row.put("amount", -12L);
        assertEquals("4", evaluate(sql, -3).toString());
        assertSame(UNKNOWN, evaluate(sql, 0));
        assertSame(UNKNOWN, evaluate(sql, 5));
        assertSame(UNKNOWN, evaluate(sql, 7));
        assertEquals("0", evaluate("0 / -7").toString());
        assertEquals("9223372036854775808", evaluate("18446744073709551616 / 2").toString());
        assertEquals("3.5", evaluate("7.0 / 2").toString());
        assertSame(UNKNOWN, evaluate("7.0 / 3"));
        assertSame(UNKNOWN, evaluate("7.0 / 0.0"));
        assertNull(evaluate("null / 0"));
        assertNull(evaluate("mod(null, 0)"));
    }

    @Test
    public void unresolvedInputNeverBecomesAnExplicitNullOrExecutesSpel() {
        for (String sql : new String[]{"1/0", "7/2", "missing", "unknown_fn(null)", "round(2, 'x')",
            "concat('x', null)", "1; select 2", "T(java.lang.Math).abs(-1)", "now()", "?", "(select 1)"}) {
            assertSame(sql, UNKNOWN, evaluate(sql));
        }
        assertNull(invoker.invoke(NativeSql.of("unsupported(1)"), mapping, row));
    }
}
