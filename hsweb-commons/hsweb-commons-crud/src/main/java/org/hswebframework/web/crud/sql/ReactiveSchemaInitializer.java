package org.hswebframework.web.crud.sql;

import reactor.core.publisher.Mono;

/** 在同一个数据库事务中协调同一 schema 的结构读取与变更。 */
public interface ReactiveSchemaInitializer {

    Mono<Void> initializeSchema(String schema, Mono<Void> initialization);
}
