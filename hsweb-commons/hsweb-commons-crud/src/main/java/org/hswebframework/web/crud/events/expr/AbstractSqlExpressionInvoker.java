package org.hswebframework.web.crud.events.expr;

import org.hswebframework.ezorm.rdb.mapping.EntityColumnMapping;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.NativeSql;
import org.hswebframework.web.crud.events.SqlExpressionInvoker;
import org.springframework.util.ConcurrentLruCache;
import reactor.function.Function3;

import java.util.Map;
import java.util.function.Function;

public abstract class AbstractSqlExpressionInvoker implements SqlExpressionInvoker {

    private final ConcurrentLruCache<String, Function3<EntityColumnMapping, Object[], Map<String, Object>, Object>> compiled =
        expressionCache(this::compile);

    // 仅缓存模板，不持有参数、列映射或实体。动态 SQL 也不能无限增长。
    static <T> ConcurrentLruCache<String, T> expressionCache(Function<String, T> compiler) {
        return new ConcurrentLruCache<>(1024, compiler);
    }

    @Override
    public Object invoke(NativeSql sql, EntityColumnMapping mapping, Map<String, Object> object) {
        return compiled.get(sql.getSql()).apply(mapping, sql.getParameters(), object);
    }

    protected abstract Function3<EntityColumnMapping, Object[], Map<String, Object>, Object> compile(String sql);

}
