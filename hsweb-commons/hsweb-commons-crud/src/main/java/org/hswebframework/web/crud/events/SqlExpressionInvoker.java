package org.hswebframework.web.crud.events;

import org.hswebframework.ezorm.rdb.mapping.EntityColumnMapping;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.NativeSql;

import java.util.Map;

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

}
