package org.hswebframework.web.crud.query;

import org.hswebframework.ezorm.core.param.Term;
import org.hswebframework.ezorm.rdb.metadata.*;
import org.hswebframework.ezorm.rdb.metadata.dialect.Dialect;
import org.hswebframework.ezorm.rdb.operator.DefaultDatabaseOperator;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.*;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.query.QueryTermsFragmentBuilder;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.term.AbstractTermFragmentBuilder;
import org.hswebframework.ezorm.rdb.operator.dml.query.QueryOperatorParameter;
import org.hswebframework.web.api.crud.entity.QueryParamEntity;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class QueryAnalyzerStrictContextTest {
    @Test
    public void reusedAnalyzerPassesEachCallsStrictContextIntoNestedTerms() {
        var database = new RDBDatabaseMetadata(Dialect.H2);
        var schema = new RDBSchemaMetadata("PUBLIC"); database.addSchema(schema); database.setCurrentSchema(schema);
        var source = table(schema, "source"); var childTable = table(schema, "child");
        source.addFeature(new AbstractTermFragmentBuilder("nested", "nested") {
            public SqlFragments createFragments(String name, RDBColumnMetadata column, Term term) {
                throw new AssertionError("build context was lost");
            }
            public SqlFragments createFragments(String name, RDBColumnMetadata column, Term term, QueryOperatorParameter query) {
                assertEquals("scope-" + term.getValue(), query.getContext().get("owner"));
                var nested = new QueryOperatorParameter(); nested.setFrom("child"); nested.setContext(query.getContext());
                nested.getWhere().add(Term.of("missing", "eq", "value"));
                return QueryTermsFragmentBuilder.of(childTable).createFragments(nested);
            }
        });
        var analyzer = new DefaultQueryHelper(DefaultDatabaseOperator.of(database)).analysis("select s.id from source s");
        for (int i = 0; i < 12; i++) {
            var query = QueryParamEntity.newQuery().and("id", "nested", i).getParam();
            query.context("owner", "scope-" + i);
            query.context(QueryOperatorParameter.STRICT_TERM_KEY, true);
            assertThrows(UnsupportedOperationException.class, () -> analyzer.refactor(query));
            query.context(QueryOperatorParameter.STRICT_TERM_KEY, false);
            assertEquals(0, analyzer.refactor(query).getParameters().length);
        }
    }

    @Test
    public void logicalStrictModeSurvivesContextReplacementWithoutChangingTheInput() {
        var database = new RDBDatabaseMetadata(Dialect.H2);
        var schema = new RDBSchemaMetadata("PUBLIC"); database.addSchema(schema); database.setCurrentSchema(schema);
        table(schema, "source");
        var analyzer = new DefaultQueryHelper(DefaultDatabaseOperator.of(database)).analysis("select id from source");
        var query = QueryParamEntity.newQuery().and("id", "unsupported", "value").getParam();
        query.setStrictTerm(true);
        Map<String, Object> context = Map.of("owner", "scope"); query.setContext(context);
        assertTrue(query.isStrictTerm());
        assertThrows(UnsupportedOperationException.class, () -> analyzer.refactor(query));
        assertSame(context, query.getContext());
        assertFalse(context.containsKey(QueryOperatorParameter.STRICT_TERM_KEY));
        query.setContext(Map.of(QueryOperatorParameter.STRICT_TERM_KEY, false));
        assertFalse(query.isStrictTerm());
        assertEquals(0, analyzer.refactor(query).getParameters().length);
    }

    @Test
    public void strictModeRejectsUnsupportedRootOperationsAndKeepsLegacyTermsWorking() {
        var database = new RDBDatabaseMetadata(Dialect.H2);
        var schema = new RDBSchemaMetadata("PUBLIC"); database.addSchema(schema); database.setCurrentSchema(schema);
        var source = table(schema, "source");
        source.addFeature(new AbstractTermFragmentBuilder("legacy", "legacy") {
            public SqlFragments createFragments(String name, RDBColumnMetadata column, Term term) {
                return PrepareSqlFragments.of().addSql(name, "= ?").addParameter(term.getValue());
            }
        });
        var analyzer = new DefaultQueryHelper(DefaultDatabaseOperator.of(database)).analysis("select id from source");
        var query = QueryParamEntity.newQuery().and("id", "unsupported", "value").getParam();
        query.context(QueryOperatorParameter.STRICT_TERM_KEY, true);
        assertThrows(UnsupportedOperationException.class, () -> analyzer.refactor(query));
        query.context(QueryOperatorParameter.STRICT_TERM_KEY, false);
        assertEquals(0, analyzer.refactor(query).getParameters().length);
        var legacy = QueryParamEntity.newQuery().and("id", "legacy", "value").getParam();
        legacy.context(QueryOperatorParameter.STRICT_TERM_KEY, true);
        assertArrayEquals(new Object[]{"value"}, analyzer.refactor(legacy).getParameters());
    }

    @Test
    public void refactorAndCountHonorTheResolvedOperatorsNullContract() {
        var database = new RDBDatabaseMetadata(Dialect.H2);
        var schema = new RDBSchemaMetadata("PUBLIC");
        database.addSchema(schema);
        database.setCurrentSchema(schema);
        var source = table(schema, "source");
        source.getColumnNow("id").addFeature(new AbstractTermFragmentBuilder("present", "present") {
            @Override
            public boolean supportsNullValue() {
                return true;
            }

            @Override
            public SqlFragments createFragments(String name, RDBColumnMetadata column, Term term) {
                assertNull(term.getValue());
                return SqlFragments.of(name, "is not null");
            }
        });
        var analyzer = new DefaultQueryHelper(DefaultDatabaseOperator.of(database)).analysis("select s.id from source s");
        var query = QueryParamEntity.of().noPaging();
        var group = new Term().and("id", "isnull", null).or("id", "present", null);
        query.getTerms().add(Term.of("id", "eq", null));
        query.getTerms().add(group);
        for (var request : List.of(analyzer.refactor(query), analyzer.refactorCount(query))) {
            String sql = request.getSql().toLowerCase(Locale.ROOT);
            assertTrue(sql, sql.contains("is null") && sql.contains(" or ") && sql.contains("is not null"));
            assertEquals(0, request.getParameters().length);
        }
        assertNull(group.getTerms().get(0).getValue());
    }

    private RDBTableMetadata table(RDBSchemaMetadata schema, String name) {
        var table = schema.newTable(name); var column = table.newColumn(); column.setName("id");
        column.setType(JdbcDataType.of(java.sql.JDBCType.VARCHAR, String.class)); table.addColumn(column);
        schema.addTable(table); return table;
    }
}
