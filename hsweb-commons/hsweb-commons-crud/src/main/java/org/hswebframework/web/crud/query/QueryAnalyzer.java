package org.hswebframework.web.crud.query;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.hswebframework.ezorm.core.FeatureId;
import org.hswebframework.ezorm.core.FeatureType;
import org.hswebframework.ezorm.core.meta.Feature;
import org.hswebframework.ezorm.rdb.executor.SqlRequest;
import org.hswebframework.ezorm.rdb.metadata.RDBColumnMetadata;
import org.hswebframework.ezorm.rdb.metadata.TableOrViewMetadata;
import org.hswebframework.ezorm.rdb.operator.DatabaseOperator;
import org.hswebframework.web.api.crud.entity.QueryParamEntity;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 查询分析器,用于分析SQL查询语句以及对SQL进行重构,追加查询条件等操作
 *
 * @author zhouhao
 * @since 4.0.16
 */
public interface QueryAnalyzer {

    /**
     * @return 原始SQL
     */
    String originalSql();

    /**
     * 基于{@link QueryParamEntity}动态条件来重构SQL,将根据动态条件添加where条件,排序等操作.
     * 查询构建上下文按本次调用传入条件扩展，严格模式不支持的操作报错；未开启时保留原行为。
     *
     * @param entity 查询条件
     * @param args   原始SQL中的预编译参数
     * @return 重构后的SQL
     */
    SqlRequest refactor(QueryParamEntity entity, Object... args);

    /**
     * 基于{@link QueryParamEntity}动态条件来重构用于查询count的SQL,通常用于分页时查询总数.
     * <pre>{@code
     *  select count(1) _total from .....
     * }</pre>
     *
     * @param entity 查询条件
     * @param args   原始SQL中的预编译参数
     * @return 重构后的SQL
     */
    SqlRequest refactorCount(QueryParamEntity entity, Object... args);

    /**
     * @return 查询信息
     */
    Select select();

    /**
     * 根据名称或者别名,查找查询语句中的列信息.
     *
     * @param name 列名、别名或者列全名
     * @return 列信息
     */
    Optional<Column> findColumn(String name);

    /**
     * 判断查询的列是否为表达式,如使用了函数: sum(num) as num
     *
     * @param name  列名
     * @param index 列序号
     * @return 是否为表达式
     */
    boolean columnIsExpression(String name, int index);

    /**
     * @return 关联表信息
     */
    List<Join> joins();

    @AllArgsConstructor
    @Getter
    class Join {

        final String alias;
        final Type type;
        final Table table;

        //  final List<Term> on;

        enum Type {
            left, right, inner
        }
    }

    @RequiredArgsConstructor
    @Getter
    class Select {
        private transient volatile Map<String, Column> columns;

        final List<Column> columnList;

        final Table table;

        public Select newSelectAlias(String alias) {
            return new Select(columnList
                                  .stream()
                                  .map(col -> col.moveOwner(alias))
                                  .collect(Collectors.toList()),
                              table.newAlias(alias));
        }

        public Optional<Column> findColumn(String name) {
            Map<String, Column> columnMap = getColumns();
            Column column = columnMap.get(name);

            if (column != null) {
                return Optional.of(column);
            }

            String snake = QueryHelperUtils.toSnake(name);
            column = columnMap.get(snake);
            if (column != null) {
                return Optional.of(column);
            }

            return Optional.empty();

        }

        @Deprecated
        public Map<String, Column> getColumns() {
            if (columns == null) {
                synchronized (this) {
                    if (columns == null) {
                        Map<String, Column> mappings = new HashMap<>();
                        for (Column column : columnList) {
                            mappings.put(column.name, column);
                            mappings.put(column.alias, column);
                            mappings.put(column.getFullName(), column);
                            mappings.put(QueryHelperUtils.toSnake(column.alias), column);
                        }
                        // 查询器跨线程复用，完整构建后再发布，避免首次并发查询误判列不存在。
                        columns = mappings;
                    }
                }
            }
            return columns;
        }
    }

    @Getter
    @AllArgsConstructor
    class Table {
        final String alias;

        final TableOrViewMetadata metadata;

        public Table newAlias(String alias) {
            return new Table(alias, metadata);
        }
    }

    @AllArgsConstructor
    @Getter
    class Column implements Feature {
        static final FeatureId<Column> FEATURE_ID = FeatureId.of("AnalyzedColumn");

        //列名
        String name;
        //别名
        String alias;
        //所有者
        String owner;
        //元数据信息
        RDBColumnMetadata metadata;

        public String getFullName() {
            return owner != null ? owner + "." + name : name;
        }

        public Column moveOwner(String owner) {
            return new Column(name, alias, owner, metadata);
        }

        @Override
        public String getId() {
            return FEATURE_ID.getId();
        }

        @Override
        public FeatureType getType() {
            return AnalyzerFeatureType.AnalyzedCol;
        }
    }

    class SelectTable extends Table {
        final Map<String, Column> columns;

        public SelectTable(String alias,
                           Map<String, Column> columns,
                           TableOrViewMetadata metadata) {
            super(alias, metadata);
            this.columns = columns;
        }

        @Override
        public Table newAlias(String alias) {
            return new SelectTable(
                alias,
                columns
                    .entrySet()
                    .stream()
                    .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        e -> e.getValue().moveOwner(alias),
                        (l, r) -> r,
                        LinkedHashMap::new
                    ))
                , metadata);
        }

        public Map<String, Column> getColumns() {
            return Collections.unmodifiableMap(columns);
        }
    }


    enum AnalyzerFeatureType implements FeatureType {
        AnalyzedCol;

        @Override
        public String getId() {
            return name();
        }

        @Override
        public String getName() {
            return name();
        }
    }

}
