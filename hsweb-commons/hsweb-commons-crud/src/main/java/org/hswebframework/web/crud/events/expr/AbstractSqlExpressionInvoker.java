package org.hswebframework.web.crud.events.expr;

import org.hswebframework.ezorm.rdb.mapping.EntityColumnMapping;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.NativeSql;
import org.hswebframework.web.crud.events.SqlExpressionInvoker;
import org.springframework.util.ConcurrentLruCache;
import reactor.function.Function3;

import java.util.Map;

public abstract class AbstractSqlExpressionInvoker implements SqlExpressionInvoker {

    // 仅缓存模板，不持有参数、列映射或实体。动态 SQL 也不能无限增长。
    private final ConcurrentLruCache<String, Function3<EntityColumnMapping, Object[], Map<String, Object>, Object>> compiled =
        new ConcurrentLruCache<>(1024, this::compile);

    final Function3<EntityColumnMapping, Object[], Map<String, Object>, Object> expression(String sql) {
        return compiled.get(sql);
    }

    @Override
    public Object invoke(NativeSql sql, EntityColumnMapping mapping, Map<String, Object> object) {
        return expression(sql.getSql()).apply(mapping, sql.getParameters(), object);
    }


    protected abstract Function3<EntityColumnMapping,Object[], Map<String, Object>, Object> compile(String sql);

}
