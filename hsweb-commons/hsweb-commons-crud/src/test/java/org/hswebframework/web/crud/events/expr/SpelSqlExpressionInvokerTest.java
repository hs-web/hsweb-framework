package org.hswebframework.web.crud.events.expr;

import org.hswebframework.ezorm.rdb.mapping.EntityColumnMapping;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.NativeSql;
import org.junit.Test;
import org.mockito.Mockito;
import reactor.function.Function3;

import java.util.Collections;
import java.util.Map;

import static org.junit.Assert.*;

public class SpelSqlExpressionInvokerTest {


    @Test
    public void legacyInvokeOverrideCanHandleOrDelegateWithoutRecursion() {
        var invoker = new SpelSqlExpressionInvoker() {
            @Override
            public Object invoke(NativeSql sql, EntityColumnMapping mapping, Map<String, Object> row) {
                return switch (sql.getSql()) {
                    case "custom()" -> 9;
                    case "unknown()" -> null;
                    default -> super.invoke(sql, mapping, row);
                };
            }
        };
        var mapping = Mockito.mock(EntityColumnMapping.class);
        var row = Map.<String, Object>of("age", 7);
        assertEquals(9, invoker.invokeOrDefault(NativeSql.of("custom()"), mapping, row, 7));
        assertEquals(7, invoker.invokeOrDefault(NativeSql.of("unknown()"), mapping, row, 7));
        assertEquals(10, invoker.invokeOrDefault(NativeSql.of("age + ?", 3), mapping, row, 7));
    }

    @Test
    public void retainsFallbackForNullAndUnsupportedSyntaxAndRebindsCachedParameters() {
        var invoker = new SpelSqlExpressionInvoker();
        var mapping = Mockito.mock(EntityColumnMapping.class);
        var row = Map.<String, Object>of("age", 7);
        assertNull(invoker.invoke(NativeSql.of("null"), mapping, row));
        assertEquals(7, invoker.invokeOrDefault(NativeSql.of("null"), mapping, row, 7));
        assertEquals(7, invoker.invokeOrDefault(NativeSql.of("coalesce(null, null)"), mapping, row, 7));
        var unsupported = NativeSql.of("case when age > 0 then 1 else 0 end");
        assertEquals(7, invoker.invokeOrDefault(unsupported, mapping, row, 7));
        assertNull(invoker.invoke(unsupported, mapping, row));
        String sql = "coalesce(age + ?, ?)";
        assertEquals(9, invoker.invokeOrDefault(NativeSql.of(sql, 2, 10), mapping, row, 7));
        assertEquals(13, invoker.invokeOrDefault(NativeSql.of(sql, 3, 13), mapping, Collections.emptyMap(), 7));
    }

    @Test
    public void test() {
        SpelSqlExpressionInvoker invoker = new SpelSqlExpressionInvoker();

        Function3<EntityColumnMapping, Object[], Map<String, Object>, Object> func = invoker.compile("name + 1 + ?");

        EntityColumnMapping mapping = Mockito.mock(EntityColumnMapping.class);

        assertEquals(13, func.apply(mapping, new Object[]{2}, Collections.singletonMap("name", 10)));

    }

    @Test
    public void testFunction() {
        SpelSqlExpressionInvoker invoker = new SpelSqlExpressionInvoker();
        EntityColumnMapping mapping = Mockito.mock(EntityColumnMapping.class);

        Function3<EntityColumnMapping, Object[], Map<String, Object>, Object> func = invoker.compile("coalesce(name,?)");

        assertEquals(2, func.apply(mapping, new Object[]{2}, Collections.emptyMap()));

        assertEquals(3, func.apply(mapping, null, Collections.singletonMap("name", 3)));

    }

    @Test
    public void testAddNull(){
        SpelSqlExpressionInvoker invoker = new SpelSqlExpressionInvoker();
        EntityColumnMapping mapping = Mockito.mock(EntityColumnMapping.class);

        Function3<EntityColumnMapping, Object[], Map<String, Object>, Object> func = invoker.compile("IFNULL(test,0) + ?");
        assertEquals(2, func.apply(mapping, new Object[]{2}, Collections.emptyMap()));

    }

    @Test
    public void testSnake() {
        SpelSqlExpressionInvoker invoker = new SpelSqlExpressionInvoker();
        EntityColumnMapping mapping = Mockito.mock(EntityColumnMapping.class);

        {
            Function3<EntityColumnMapping,Object[], Map<String, Object>, Object> func = invoker.compile("count_value + ?");

            assertEquals(12, func.apply(mapping,new Object[]{2}, Collections.singletonMap("countValue", 10)));

        }
        {
            Mockito.when(mapping.getPropertyByColumnName("_count_v"))
                   .thenReturn(java.util.Optional.of("countValue"));
            Function3<EntityColumnMapping,Object[], Map<String, Object>, Object> func = invoker.compile("_count_v + ?");

            assertEquals(12, func.apply(mapping,new Object[]{2}, Collections.singletonMap("countValue", 10)));

        }


    }

}