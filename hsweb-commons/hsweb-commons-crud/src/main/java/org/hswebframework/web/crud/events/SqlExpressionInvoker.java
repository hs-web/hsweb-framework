package org.hswebframework.web.crud.events;

import org.hswebframework.ezorm.rdb.mapping.EntityColumnMapping;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.NativeSql;

import java.util.Map;

public interface SqlExpressionInvoker {

    Object invoke(NativeSql sql, EntityColumnMapping mapping, Map<String,Object> object);

    /** 仅在无法推算时返回 fallback。保留已有求值器以 null 表示无法推算的约定。 */
    default Object invokeOrDefault(NativeSql sql, EntityColumnMapping mapping,
                                   Map<String, Object> object, Object fallback) {
        Object value = invoke(sql, mapping, object);
        return value == null ? fallback : value;
    }

}
