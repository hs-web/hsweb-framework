package org.hswebframework.web.crud.events;

import org.hswebframework.ezorm.rdb.mapping.EntityColumnMapping;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.NativeSql;

import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Supplier;

@FunctionalInterface
public interface SqlExpressionInvoker {

    Object invoke(NativeSql sql, EntityColumnMapping mapping, Map<String, Object> object);

    /**
     * 默认按旧约定将 invoke 返回的 null 视为无法推算。
     * 能区分 SQL NULL 和求值失败的实现可覆盖此方法，仅在失败时返回 fallback。
     */
    default Object invokeOrDefault(NativeSql sql, EntityColumnMapping mapping,
                                   Map<String, Object> object, Object fallback) {
        Object value = invoke(sql, mapping, object);
        return value == null ? fallback : value;
    }

    /**
     * 在首次遇到表达式时绑定一行写前数据。默认实现为同一行的所有赋值共享完整映射。
     * 返回的函数接收表达式和目标属性名，不应跨行复用。
     */
    default BiFunction<NativeSql, String, Object> bind(EntityColumnMapping mapping, Object before,
                                                      Supplier<Map<String, Object>> fullMapping) {
        Map<String, Object> row = fullMapping.get();
        return (sql, property) -> invokeOrDefault(sql, mapping, row, row.get(property));
    }
}
