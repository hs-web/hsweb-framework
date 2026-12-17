package org.hswebframework.web.crud.events.expr;

import lombok.RequiredArgsConstructor;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import org.apache.commons.lang3.StringUtils;
import org.hswebframework.ezorm.rdb.codec.BooleanValueCodec;
import org.hswebframework.ezorm.rdb.mapping.EntityColumnMapping;
import org.hswebframework.ezorm.rdb.operator.builder.fragments.NativeSql;
import org.hswebframework.ezorm.rdb.utils.PropertyUtils;
import org.hswebframework.web.crud.query.QueryHelperUtils;
import reactor.function.Function3;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * 基于写前行推算 NativeSql 赋值。仅编译支持的标量表达式，不执行 SQL。
 */
public class JSqlParserSqlExpressionInvoker extends AbstractSqlExpressionInvoker {

    // SQL NULL（包括条件的 UNKNOWN）是合法的求值结果，不能与无法推算混淆。
    private static final Object UNRESOLVED = new Object();

    @FunctionalInterface
    private interface Columns {
        Object read(String key);
    }

    private interface Value extends Function3<EntityColumnMapping, Object[], Map<String, Object>, Object> {
        Object apply(EntityColumnMapping mapping, Object[] args, Columns columns);

        @Override
        default Object apply(EntityColumnMapping mapping, Object[] args, Map<String, Object> row) {
            return apply(mapping, args, key -> row.getOrDefault(key, UNRESOLVED));
        }
    }

    /** 保留已有调用入口，等价于直接构造。 */
    public static JSqlParserSqlExpressionInvoker createDefault() {
        return new JSqlParserSqlExpressionInvoker();
    }

    @Override
    public BiFunction<NativeSql, String, Object> bind(EntityColumnMapping mapping, Object before,
                                                    Supplier<Map<String, Object>> fullMapping) {
        // 子类可能重写 invokeOrDefault，或编译出非 Value 的函数，沿用完整 Map 的调用链。
        if (getClass() != JSqlParserSqlExpressionInvoker.class) {
            return super.bind(mapping, before, fullMapping);
        }
        Columns row = new EntityColumns(mapping, before, fullMapping);
        return (sql, property) -> {
            Object value;
            try {
                Value compiled = (Value) expression(sql.getSql());
                value = compiled.apply(mapping, sql.getParameters(), row);
            } catch (ArithmeticException | IllegalArgumentException error) {
                value = UNRESOLVED;
            }
            return value == UNRESOLVED
                ? PropertyUtils.getProperty(before, property, mapping).orElse(null)
                : value;
        };
    }

    @RequiredArgsConstructor
    private static final class EntityColumns implements Columns {
        private final EntityColumnMapping mapping;
        private final Object before;
        private final Supplier<Map<String, Object>> fullMapping;
        private Map<String, Object> full;

        @Override
        public Object read(String key) {
            String property = mapping.getPropertyByColumnName(key).orElse(null);
            if (property != null || mapping.getColumnByProperty(key).isPresent()) {
                return PropertyUtils.getProperty(before, property == null ? key : property, mapping).orElse(null);
            }
            // 旧映射还包含非持久化属性。展开后，已映射列仍由 ORM 读取。
            if (full == null) full = fullMapping.get();
            return full.getOrDefault(key, UNRESOLVED);
        }
    }

    @Override
    public Object invoke(NativeSql sql, EntityColumnMapping mapping, Map<String, Object> row) {
        return invokeOrDefault(sql, mapping, row, null);
    }

    @Override
    public Object invokeOrDefault(NativeSql sql, EntityColumnMapping mapping,
                                  Map<String, Object> row, Object fallback) {
        try {
            Object result = super.invoke(sql, mapping, row);
            return result == UNRESOLVED ? fallback : result;
        } catch (ArithmeticException | IllegalArgumentException error) {
            return fallback;
        }
    }

    @Override
    protected Function3<EntityColumnMapping, Object[], Map<String, Object>, Object> compile(String sql) {
        try {
            return compile(CCJSqlParserUtil.parseExpression(sql, false));
        } catch (JSQLParserException | RuntimeException error) {
            return constant(UNRESOLVED);
        }
    }

    private static Value constant(Object value) {
        return (mapping, args, row) -> value;
    }

    private static Value compile(Expression expr) {
        if (expr == null || expr instanceof NullValue) return constant(null);
        if (expr instanceof Parenthesis paren) return compile(paren.getExpression());
        if (expr instanceof StringValue str) return constant(str.getNotExcapedValue());
        if (expr instanceof LongValue || expr instanceof DoubleValue) return constant(new BigDecimal(expr.toString()));
        if (expr instanceof JdbcParameter param) {
            int index = param.getIndex() - 1;
            return (m, args, row) -> args != null && index >= 0 && index < args.length ? args[index] : UNRESOLVED;
        }
        if (expr instanceof Column column && column.getTable() == null) {
            return column(column.getColumnName());
        }
        if (expr instanceof CaseExpression choice) return choice(choice);
        if (expr instanceof Function fn) return function(fn);
        if (expr instanceof IsNullExpression test) {
            Value operand = compile(test.getLeftExpression());
            boolean negated = test.isNot();
            return (m, args, row) -> {
                Object value = operand.apply(m, args, row);
                return value == UNRESOLVED ? UNRESOLVED : (value == null) != negated;
            };
        }
        if (expr instanceof NotExpression not) {
            Value operand = compile(not.getExpression());
            return (m, args, row) -> {
                Object value = operand.apply(m, args, row);
                return value instanceof Boolean flag ? !flag : value == null ? null : UNRESOLVED;
            };
        }
        if (expr instanceof SignedExpression signed) {
            Value operand = compile(signed.getExpression());
            if (signed.getSign() == '+') return operand;
            if (signed.getSign() == '-') return (m, args, row) ->
                arithmetic("-", BigDecimal.ZERO, operand.apply(m, args, row));
        }
        if (expr instanceof BinaryExpression binary) {
            Value left = compile(binary.getLeftExpression());
            Value right = compile(binary.getRightExpression());
            String op = binary.getStringExpression().toUpperCase(Locale.ROOT);
            return switch (op) {
                case "AND", "OR" -> logical(left, right, op.equals("OR"));
                case "+", "-", "*", "/", "%" -> arithmetic(op, left, right);
                case "=", "<>", "!=", "<", "<=", ">", ">=" -> (m, args, row) ->
                    compare(op, left.apply(m, args, row), right.apply(m, args, row));
                default -> constant(UNRESOLVED);
            };
        }
        return constant(UNRESOLVED);
    }

    private static Value column(String name) {
        if ("true".equalsIgnoreCase(name)) return constant(true);
        if ("false".equalsIgnoreCase(name)) return constant(false);
        if ((name.startsWith("\"") && name.endsWith("\"")) || (name.startsWith("`") && name.endsWith("`"))) {
            name = name.substring(1, name.length() - 1);
        }
        String key = name;
        String camel = QueryHelperUtils.toHump(key);
        return (mapping, args, row) -> {
            Object value = row.read(key);
            if (value == null || value instanceof String || value instanceof Number) return value;

            var column = mapping.getColumnByName(key).orElse(null);
            if (value == UNRESOLVED) {
                String property = mapping.getPropertyByColumnName(key).orElse(column == null ? camel : column.getAlias());
                value = row.read(property);
            }
            // 比较时使用列的存储值，不对所有字段重跑写入编码器。
            if (column == null) return value instanceof Enum<?> ? UNRESOLVED : value;
            if (value instanceof Enum<?> || value instanceof Boolean && column.getValueCodec() instanceof BooleanValueCodec) {
                return column.encode(value);
            }
            return value;
        };
    }

    private static Value choice(CaseExpression expr) {
        Value subject = expr.getSwitchExpression() == null ? null : compile(expr.getSwitchExpression());
        List<WhenClause> clauses = expr.getWhenClauses();
        Value[] tests = new Value[clauses.size()];
        Value[] results = new Value[clauses.size()];
        for (int i = 0; i < clauses.size(); i++) {
            tests[i] = compile(clauses.get(i).getWhenExpression());
            results[i] = compile(clauses.get(i).getThenExpression());
        }
        Value otherwise = compile(expr.getElseExpression());
        return (m, args, row) -> {
            Object key = subject == null ? null : subject.apply(m, args, row);
            if (key == UNRESOLVED) return UNRESOLVED;
            for (int i = 0; i < tests.length; i++) {
                Object test = tests[i].apply(m, args, row);
                if (subject != null) test = compare("=", key, test);
                if (Boolean.TRUE.equals(test)) return results[i].apply(m, args, row);
                if (test != null && !Boolean.FALSE.equals(test)) return UNRESOLVED;
            }
            return otherwise.apply(m, args, row);
        };
    }

    // FALSE AND x、TRUE OR x 可直接确定。其他情况按 SQL 三值逻辑合并。
    private static Value logical(Value left, Value right, boolean decisive) {
        return (m, args, row) -> {
            Object a = left.apply(m, args, row);
            if (a instanceof Boolean b && b == decisive) return a;
            if (a != null && !(a instanceof Boolean)) return UNRESOLVED;
            Object b = right.apply(m, args, row);
            if (b instanceof Boolean flag && flag == decisive) return b;
            if (b != null && !(b instanceof Boolean)) return UNRESOLVED;
            return a == null ? null : b;
        };
    }

    private static Object compare(String op, Object left, Object right) {
        if (left == UNRESOLVED || right == UNRESOLVED) return UNRESOLVED;
        if (left == null || right == null) return null;
        int order;
        if (left instanceof Number a && right instanceof Number b) {
            if (floating(a) || floating(b)) {
                double x = a.doubleValue(), y = b.doubleValue();
                if (!Double.isFinite(x) || !Double.isFinite(y)) return UNRESOLVED;
                order = x == y ? 0 : Double.compare(x, y);
            } else {
                order = decimal(a).compareTo(decimal(b));
            }
        } else if (left instanceof String a && right instanceof String b) {
            order = a.compareTo(b);
        } else if (left instanceof Boolean a && right instanceof Boolean b) {
            order = a.compareTo(b);
        } else {
            return UNRESOLVED;
        }
        return switch (op) {
            case "=" -> order == 0;
            case "!=", "<>" -> order != 0;
            case "<" -> order < 0;
            case "<=" -> order <= 0;
            case ">" -> order > 0;
            default -> order >= 0;
        };
    }

    private static boolean floating(Number value) {
        return value instanceof Double || value instanceof Float;
    }

    private static BigDecimal decimal(Number value) {
        if (value instanceof BigDecimal decimal) return decimal;
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return BigDecimal.valueOf(value.longValue());
        }
        return new BigDecimal(value.toString());
    }

    private static Value arithmetic(String op, Value left, Value right) {
        return (m, args, row) -> arithmetic(op, left.apply(m, args, row), right.apply(m, args, row));
    }

    private static Object arithmetic(String op, Object left, Object right) {
        if (left == UNRESOLVED || right == UNRESOLVED) return UNRESOLVED;
        if (left == null || right == null) return null;
        if (!(left instanceof Number a && right instanceof Number b)) return UNRESOLVED;
        if (floating(a) || floating(b)) {
            double x = a.doubleValue(), y = b.doubleValue();
            double result = switch (op) {
                case "+" -> x + y;
                case "-" -> x - y;
                case "*" -> x * y;
                case "%" -> x % y;
                default -> x / y;
            };
            return Double.isFinite(result) ? result : UNRESOLVED;
        }
        BigDecimal x = decimal(a), y = decimal(b);
        return switch (op) {
            case "+" -> x.add(y);
            case "-" -> x.subtract(y);
            case "*" -> x.multiply(y);
            case "%" -> y.signum() == 0 ? UNRESOLVED : x.remainder(y);
            default -> {
                if (y.signum() == 0) yield UNRESOLVED;
                if (x.scale() != 0 || y.scale() != 0) yield x.divide(y);
                // 整数不能整除时各库结果不同。用乘回校验整除，避免循环小数逐行抛异常。
                BigDecimal quotient = x.divide(y, RoundingMode.DOWN);
                yield quotient.multiply(y).compareTo(x) == 0 ? quotient : UNRESOLVED;
            }
        };
    }

    private static Value function(Function fn) {
        String name = fn.getName().toUpperCase(Locale.ROOT);
        if (fn.isDistinct() || fn.isAllColumns() || fn.getOrderByElements() != null
            || fn.getAttribute() != null || fn.getKeep() != null) return constant(UNRESOLVED);
        List<Expression> params;
        if (fn.getNamedParameters() != null) {
            // SUBSTRING(value FROM start [FOR length])
            var named = fn.getNamedParameters();
            if (!"SUBSTRING".equals(name) || named.getNames().size() < 2
                || !"from".equalsIgnoreCase(named.getNames().get(1))) {
                return constant(UNRESOLVED);
            }
            params = named.getExpressions();
        } else if (fn.getParameters() != null) {
            params = fn.getParameters().getExpressions();
        } else {
            return constant(UNRESOLVED);
        }
        Value[] values = params.stream().map(JSqlParserSqlExpressionInvoker::compile).toArray(Value[]::new);
        int count = values.length;
        if (count == 0) return constant(UNRESOLVED);
        if (name.equals("MOD") && count == 2) return arithmetic("%", values[0], values[1]);
        if (name.equals("COALESCE") || name.equals("IFNULL") && count == 2) {
            return (m, args, row) -> {
                for (Value value : values) {
                    Object item = value.apply(m, args, row);
                    if (item != null) return item;
                }
                return null;
            };
        }
        if (name.equals("CONCAT")) {
            return (m, args, row) -> {
                StringBuilder result = new StringBuilder();
                for (Value value : values) {
                    Object item = value.apply(m, args, row);
                    // 不同数据库对 NULL 的拼接语义不同。
                    if (item == null || item == UNRESOLVED) return UNRESOLVED;
                    result.append(item);
                }
                return result.toString();
            };
        }
        if (name.equals("NULLIF") && count == 2) {
            return (m, args, row) -> {
                Object first = values[0].apply(m, args, row);
                Object equal = compare("=", first, values[1].apply(m, args, row));
                if (equal == UNRESOLVED) return UNRESOLVED;
                return Boolean.TRUE.equals(equal) ? null : first;
            };
        }
        if (count == 1) {
            return switch (name) {
                case "LOWER" -> string(values[0], text -> text.toLowerCase(Locale.ROOT));
                case "UPPER" -> string(values[0], text -> text.toUpperCase(Locale.ROOT));
                case "TRIM" -> string(values[0], text -> StringUtils.strip(text, " "));
                case "CHAR_LENGTH", "CHARACTER_LENGTH" -> string(values[0], text -> text.codePointCount(0, text.length()));
                case "ABS" -> number(values[0], BigDecimal::abs);
                case "CEIL", "CEILING" -> number(values[0], value -> value.setScale(0, RoundingMode.CEILING));
                case "FLOOR" -> number(values[0], value -> value.setScale(0, RoundingMode.FLOOR));
                case "ROUND" -> number(values[0], value -> value.setScale(0, RoundingMode.HALF_UP));
                default -> constant(UNRESOLVED);
            };
        }
        if (name.equals("ROUND") && count == 2) {
            return (m, args, row) -> {
                Object first = values[0].apply(m, args, row);
                Object second = values[1].apply(m, args, row);
                if (first == UNRESOLVED || second == UNRESOLVED) return UNRESOLVED;
                if (first == null || second == null) return null;
                if (!(first instanceof Number a && second instanceof Number b)) return UNRESOLVED;
                BigDecimal value = decimal(a);
                int scale = decimal(b).intValueExact();
                if (scale < (long) value.scale() - value.precision()) return BigDecimal.ZERO;
                return scale >= value.scale() ? value : value.setScale(scale, RoundingMode.HALF_UP);
            };
        }
        boolean replace = "REPLACE".equals(name) && count == 3;
        if (!replace && !("SUBSTRING".equals(name) && count <= 3)) return constant(UNRESOLVED);
        return (m, args, row) -> {
            Object first = values[0].apply(m, args, row);
            Object second = values[1].apply(m, args, row);
            Object third = count == 3 ? values[2].apply(m, args, row) : null;
            if (first == UNRESOLVED || second == UNRESOLVED || third == UNRESOLVED) return UNRESOLVED;
            if (first == null || second == null || count == 3 && third == null) return null;
            if (!(first instanceof String text)) return UNRESOLVED;
            if (!replace) return substring(text, second, third);
            if (!(second instanceof String from) || !(third instanceof String to)) return UNRESOLVED;
            return from.isEmpty() ? text : text.replace(from, to);
        };
    }

    private static Value string(Value input, java.util.function.Function<String, Object> operation) {
        return (m, args, row) -> {
            Object value = input.apply(m, args, row);
            if (value == null) return null;
            return value instanceof String text ? operation.apply(text) : UNRESOLVED;
        };
    }

    private static Value number(Value input, java.util.function.UnaryOperator<BigDecimal> operation) {
        return (m, args, row) -> {
            Object value = input.apply(m, args, row);
            if (value == null) return null;
            return value instanceof Number n ? operation.apply(decimal(n)) : UNRESOLVED;
        };
    }

    private static Object substring(String value, Object start, Object length) {
        if (!(start instanceof Number pos) || length != null && !(length instanceof Number)) return UNRESOLVED;
        int offset = decimal(pos).intValueExact();
        int size = length == null ? Integer.MAX_VALUE : decimal((Number) length).intValueExact();
        if (offset < 1 || size < 0) return UNRESOLVED;
        int chars = value.codePointCount(0, value.length());
        if (offset > chars) return "";
        int begin = value.offsetByCodePoints(0, offset - 1);
        return value.substring(begin, value.offsetByCodePoints(begin, Math.min(size, chars - offset + 1)));
    }
}
