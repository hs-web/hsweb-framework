package org.hswebframework.web.crud.sql;

import reactor.core.publisher.Mono;

/** 让整个初始化流程共用同一事务连接，避免逐条 DDL 再开启独立事务。 */
public interface ReactiveSchemaInitializer {

    Mono<Void> initializeSchema(Mono<Void> initialization);
}
