/*
 *  Copyright (c) 2026 Contributors to the Eclipse Foundation
 *   All rights reserved. This program and the accompanying materials
 *   are made available under the terms of the Eclipse Public License 2.0
 *   and Apache License v2.0 which accompanies this distribution.
 *   The Eclipse Public License is available at https://www.eclipse.org/legal/epl-2.0
 *   and the Apache License v2.0 is available at https://www.apache.org/licenses/LICENSE-2.0.
 *
 *   You may elect to redistribute this code under either of these licenses.
 *
 *   Contributors:
 *
 *   Otavio Santana
 */
package org.eclipse.jnosql.databases.oracle.communication;

import oracle.nosql.driver.values.FieldValue;
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.ValueUtil;
import org.eclipse.jnosql.communication.driver.ReferenceTokens;
import org.eclipse.jnosql.communication.function.ArgumentType;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.FunctionSignature;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.eclipse.jnosql.communication.function.ResultType;
import org.eclipse.jnosql.communication.function.ScalarOperation;
import org.eclipse.jnosql.communication.function.StandardFunction;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.CriteriaOperand;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.eclipse.jnosql.databases.oracle.communication.TableCreationConfiguration.JSON_FIELD;

/**
 * Translates a predicate that has a {@link CriteriaOperand.Function} operand into an Oracle NoSQL SQL boolean
 * expression.
 * <p>
 * Constants are always bound as positional variables, attribute paths are validated identifiers and the function
 * structure is kept as nested SQL expressions. The semantics follow the shared function contract with these
 * exceptions, which come from Oracle NoSQL itself:
 * <ul>
 *     <li>a stored attribute that is not a string makes the string functions return null instead of failing,
 *     and a stored attribute that is not a number makes {@code ABS} return null;</li>
 *     <li>{@code ABS} does not report an overflow ({@code ABS(Long.MIN_VALUE)} is not rejected);</li>
 *     <li>the {@code _id} attribute is stored with the entity name prefix and is not supported as an operand.</li>
 * </ul>
 * {@code LENGTH}, {@code LEFT} and {@code RIGHT} count Unicode code points and {@code LOWER} and {@code UPPER}
 * use the full Unicode case mapping, as the shared contract requires.
 * <p>
 * The scalar operations reuse the same translation:
 * <ul>
 *     <li>an attribute-to-attribute comparison ({@link ReferenceToken}) is a validated attribute path, never a
 *     variable;</li>
 *     <li>{@code ADD}, {@code SUBTRACT}, {@code MULTIPLY}, {@code DIVIDE}, {@code NEGATE} and {@code POSITIVE} are
 *     parenthesized SQL operators evaluated only when every stored operand is a number, otherwise the result is null. Integer
 *     arithmetic overflow wraps silently instead of failing as the Java contract does;</li>
 *     <li>{@code CONCAT} uses {@code concat}, and a stored operand that is not a string makes the result null;</li>
 *     <li>{@code LIKE ... ESCAPE} binds a regular expression built by the driver for {@code regex_like}, so the
 *     pattern and the escape must be values;</li>
 *     <li>calculated {@code UPDATE} assignments are not supported, see {@code DefaultOracleNoSQLDocumentManager}.</li>
 * </ul>
 */
final class OracleNativeFunction {

    private static final String DATABASE = "Oracle NoSQL";

    private final String table;

    private OracleNativeFunction(String table) {
        this.table = table;
    }

    /**
     * Converts a native predicate.
     *
     * @param condition the native condition
     * @param table     the table that qualifies the attributes
     * @param params    the positional variables that receive the constants
     * @return the SQL boolean expression, wrapped in parentheses
     * @throws UnsupportedOperationException when the predicate or a function cannot be translated
     */
    static String convert(CriteriaCondition condition, String table, List<FieldValue> params) {
        var predicate = new OracleNativeFunction(table).predicate(condition);
        params.addAll(predicate.params());
        return predicate.text();
    }

    /**
     * A SQL fragment with the variables it binds, in order of appearance.
     * A fragment that is repeated in an expression repeats its variables as well.
     */
    // guards are the type checks of the stored numeric operands, evaluated before an arithmetic expression
    private record Sql(String text, boolean string, List<FieldValue> params, List<String> guards) {

        Sql(String text, boolean string, List<FieldValue> params) {
            this(text, string, params, List.of());
        }

        static Sql of(String text, boolean string) {
            return new Sql(text, string, List.of());
        }

        Sql sealed() {
            if (guards.isEmpty()) {
                return this;
            }
            return new Sql("CASE WHEN " + String.join(" AND ", guards) + " THEN " + text + " END", string, params);
        }

        static Sql compose(boolean string, Object... parts) {
            var text = new StringBuilder();
            var params = new ArrayList<FieldValue>();
            for (Object part : parts) {
                if (part instanceof Sql sql) {
                    text.append(sql.text());
                    params.addAll(sql.params());
                } else if (part instanceof FieldValue value) {
                    params.add(value);
                } else {
                    text.append(part);
                }
            }
            return new Sql(text.toString(), string, params);
        }
    }

    /**
     * Checks whether an ordinary predicate compares an attribute with another attribute.
     *
     * @param condition the condition
     * @return {@code true} when the value of the predicate has a {@link ReferenceToken}
     */
    static boolean isReference(CriteriaCondition condition) {
        return switch (condition.condition()) {
            case AND, OR, NOT, IGNORE_CASE -> false;
            default -> !condition.isNative() && ReferenceTokens.contains(condition.element().value());
        };
    }

    private Sql predicate(CriteriaCondition condition) {
        var left = condition.leftOperand();
        var right = condition.rightOperand();
        Condition type = condition.condition();
        return Sql.compose(false, "(", switch (type) {
            case EQUALS -> equality(left, right);
            case GREATER_THAN -> comparison(" > ", left, right);
            case GREATER_EQUALS_THAN -> comparison(" >= ", left, right);
            case LESSER_THAN -> comparison(" < ", left, right);
            case LESSER_EQUALS_THAN -> comparison(" <= ", left, right);
            case LIKE -> like(left, right);
            case IN -> in(left, right);
            case BETWEEN -> between(left, right);
            default -> throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the "
                    + type + " condition with a native function operand");
        }, ")");
    }

    private Sql equality(CriteriaOperand left, CriteriaOperand right) {
        if (left instanceof CriteriaOperand.Function function
                && ScalarOperation.find(function.function().name()).filter(ScalarOperation.LIKE::equals).isPresent()) {
            if (right instanceof CriteriaOperand.Constant constant && Boolean.TRUE.equals(constant.value().get())) {
                return function(function.function());
            }
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE as a "
                    + "predicate that must be true");
        }
        if (isNull(right)) {
            return nullEquality(expression(left));
        }
        if (isNull(left)) {
            return nullEquality(expression(right));
        }
        return comparison(" = ", left, right);
    }

    private static Sql nullEquality(Sql expression) {
        return Sql.compose(false, "(", expression, " = null OR ", expression, " IS NULL OR NOT EXISTS ",
                expression, ")");
    }

    private Sql comparison(String operator, CriteriaOperand left, CriteriaOperand right) {
        var leftExpression = expression(left);
        var rightExpression = expression(right);
        if (!reference(left) && !reference(right)) {
            return Sql.compose(false, leftExpression, operator, rightExpression);
        }
        // Oracle treats two empty sequences as equal, so an attribute comparison requires both operands to exist
        return Sql.compose(false, "(", leftExpression, operator, rightExpression, " AND EXISTS ", leftExpression,
                " AND EXISTS ", rightExpression, ")");
    }

    private static boolean reference(CriteriaOperand operand) {
        return switch (operand) {
            case CriteriaOperand.Constant constant -> ReferenceTokens.calculated(constant.value()).isPresent();
            default -> false;
        };
    }

    private Sql like(CriteriaOperand left, CriteriaOperand right) {
        if (left instanceof CriteriaOperand.Function function
                && function.function().signature().map(FunctionSignature::result)
                .filter(result -> result != ResultType.STRING).isPresent()) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support LIKE on the "
                    + "numeric result of native " + function.function().name());
        }
        var leftExpression = expression(left);
        var pattern = OracleNoSqlLikeConverter.INSTANCE.convert(constant(right, "LIKE").value().get());
        return Sql.compose(false, "regex_like(", leftExpression, ", ", parameter(pattern), ")");
    }

    private Sql in(CriteriaOperand left, CriteriaOperand right) {
        var leftExpression = expression(left);
        List<Object> values = ValueUtil.convertToList(constant(right, "IN").value());
        return Sql.compose(false, leftExpression, " IN ?[]", FieldValueConverter.INSTANCE.of(values));
    }

    private Sql between(CriteriaOperand left, CriteriaOperand right) {
        var leftExpression = expression(left);
        List<Object> values = ValueUtil.convertToList(constant(right, "BETWEEN").value());
        return Sql.compose(false, leftExpression, " BETWEEN ", parameter(values.get(0)), " AND ",
                parameter(values.get(1)));
    }

    private CriteriaOperand.Constant constant(CriteriaOperand operand, String predicate) {
        if (operand instanceof CriteriaOperand.Constant constant) {
            if (ReferenceTokens.contains(constant.value())) {
                throw new UnsupportedOperationException("The " + DATABASE + " driver does not support " + predicate
                        + " with an attribute reference");
            }
            return constant;
        }
        throw new UnsupportedOperationException("The " + DATABASE + " driver does not support " + predicate
                + " with a native function as the right operand");
    }

    private static boolean isNull(CriteriaOperand operand) {
        return operand instanceof CriteriaOperand.Constant constant && constant.value().isNull();
    }

    private Sql expression(CriteriaOperand operand) {
        return switch (operand) {
            case CriteriaOperand.Attribute attribute -> Sql.of(attribute(attribute.name()), false);
            case CriteriaOperand.Constant constant -> constantExpression(constant);
            case CriteriaOperand.Function function -> value(function);
        };
    }

    private Sql value(CriteriaOperand.Function operand) {
        if (ScalarOperation.find(operand.function().name()).filter(ScalarOperation.LIKE::equals).isPresent()) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE as a "
                    + "predicate that must be true");
        }
        return function(operand.function());
    }

    private Sql constantExpression(CriteriaOperand.Constant constant) {
        var calculated = ReferenceTokens.calculated(constant.value());
        if (calculated.isPresent() && calculated.get() instanceof ReferenceToken reference) {
            return Sql.of(attribute(reference.value()), false);
        }
        if (ReferenceTokens.contains(constant.value())) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support an attribute "
                    + "reference inside a collection");
        }
        return parameter(ValueUtil.convert(constant.value()));
    }

    private Sql function(NativeFunction function) {
        return translate(function).sealed();
    }

    private Sql translate(NativeFunction function) {
        var signature = function.signature().orElseThrow(() -> new UnsupportedOperationException(
                "The " + DATABASE + " driver does not support the native function " + function.name()));
        var arguments = function.arguments();
        var types = signature.parameters();
        var rendered = new Sql[arguments.size()];
        boolean nullResult = false;
        for (int index = 0; index < rendered.length; index++) {
            var argument = arguments.get(index);
            if (isNullConstant(argument)) {
                nullResult = true;
            }
            rendered[index] = signature == ScalarOperation.LIKE && index > 0 ? null
                    : argument(signature, index, types.get(index), argument);
        }
        if (signature == ScalarOperation.LIKE) {
            return likeEscape(rendered[0], arguments, nullResult);
        }
        if (nullResult) {
            return Sql.of("null", true);
        }
        var text = rendered[0];
        if (signature == ScalarOperation.DIVIDE && isZero(value(arguments.get(1)))) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support a division by "
                    + "zero because the database fails instead of returning a value");
        }
        if (signature instanceof ScalarOperation operation) {
            return scalar(operation, rendered);
        }
        return switch ((StandardFunction) signature) {
            case ABS -> Sql.compose(false, "abs(", text, ")");
            case LOWER -> guarded(text, "lower(", text, ")");
            case UPPER -> guarded(text, "upper(", text, ")");
            case LENGTH -> guarded(text, "length(", text, ")");
            case LEFT -> guarded(text, left(text, rendered[1]));
            case RIGHT -> guarded(text, right(text, rendered[1]));
        };
    }

    private static Sql scalar(ScalarOperation operation, Sql[] rendered) {
        var arithmetic = switch (operation) {
            case ADD -> Sql.compose(false, "(", rendered[0], " + ", rendered[1], ")");
            case SUBTRACT -> Sql.compose(false, "(", rendered[0], " - ", rendered[1], ")");
            case MULTIPLY -> Sql.compose(false, "(", rendered[0], " * ", rendered[1], ")");
            case DIVIDE -> Sql.compose(false, "(", rendered[0], " / ", rendered[1], ")");
            case NEGATE -> Sql.compose(false, "(-", rendered[0], ")");
            case POSITIVE -> Sql.compose(false, "(", rendered[0], " * 1)");
            case CONCAT -> concat(rendered[0], rendered[1]);
            case LIKE -> throw new UnsupportedOperationException("LIKE is translated with its escape character");
        };
        if (operation == ScalarOperation.CONCAT) {
            return arithmetic;
        }
        var guards = new ArrayList<String>();
        for (Sql operand : rendered) {
            operand.guards().stream().filter(guard -> !guards.contains(guard)).forEach(guards::add);
        }
        return new Sql(arithmetic.text(), false, arithmetic.params(), guards);
    }

    private static Sql concat(Sql first, Sql second) {
        var body = Sql.compose(true, "concat(", first, ", ", second, ")");
        var conditions = new ArrayList<Object>();
        for (Sql operand : List.of(first, second)) {
            if (!operand.string()) {
                conditions.add(conditions.isEmpty() ? "" : " AND ");
                conditions.add(operand);
                conditions.add(" IS OF TYPE (ONLY STRING)");
            }
        }
        if (conditions.isEmpty()) {
            return body;
        }
        var guard = new ArrayList<Object>();
        guard.add("CASE WHEN ");
        guard.addAll(conditions);
        guard.add(" THEN ");
        guard.add(body);
        guard.add(" ELSE null END");
        return Sql.compose(true, guard.toArray());
    }

    private Sql likeEscape(Sql input, List<FunctionArgument> arguments, boolean nullResult) {
        if (isStored(arguments.get(1)) || isStored(arguments.get(2))) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE with a "
                    + "pattern and an escape that are values");
        }
        if (nullResult) {
            return Sql.of("null", true);
        }
        var pattern = value(arguments.get(1));
        var escape = value(arguments.get(2));
        if (!(pattern instanceof String text) || !(escape instanceof String escapeText)) {
            throw new IllegalArgumentException("Invalid argument type for LIKE: the pattern and the escape must be strings");
        }
        var regex = OracleNoSqlLikeConverter.INSTANCE.convert(text, escapeText);
        return Sql.compose(false, "regex_like(", guarded(input, input), ", ", parameter(regex), ")");
    }

    private static boolean isZero(Object value) {
        return value instanceof Number number && new java.math.BigDecimal(number.toString()).signum() == 0;
    }

    private static boolean isStored(FunctionArgument argument) {
        return argument instanceof FunctionArgument.AttributePath || argument instanceof FunctionArgument.NativeArgument;
    }

    private static Object value(FunctionArgument argument) {
        return switch (argument) {
            case FunctionArgument.Literal literal -> literal.value();
            case FunctionArgument.ValueArgument value -> value.value().get();
            case FunctionArgument.EvaluableArgument nested -> nested.function().get();
            default -> null;
        };
    }

    // substring returns null for an empty string or a start at the end, so those cases are explicit.
    // Oracle NoSQL function names are case sensitive and must be lowercase.
    private static Sql left(Sql text, Sql length) {
        return Sql.compose(true, "CASE WHEN length(", text, ") = 0 OR ", length, " = 0 THEN '' ELSE substring(",
                text, ", 0, ", length, ") END");
    }

    private static Sql right(Sql text, Sql length) {
        return Sql.compose(true, "CASE WHEN length(", text, ") = 0 OR ", length, " = 0 THEN '' WHEN ", length,
                " >= length(", text, ") THEN ", text, " ELSE substring(", text, ", length(", text, ") - ", length,
                ") END");
    }

    // Oracle NoSQL coerces numbers to strings, so a stored attribute must be checked before a string function
    private static Sql guarded(Sql argument, Object... expression) {
        var body = Sql.compose(true, expression);
        if (argument.string()) {
            return body;
        }
        return Sql.compose(true, "CASE WHEN ", argument, " IS OF TYPE (ONLY STRING) THEN ", body, " ELSE null END");
    }

    private static boolean isNullConstant(FunctionArgument argument) {
        if (argument instanceof FunctionArgument.Literal literal) {
            return literal.value() == null;
        }
        if (argument instanceof FunctionArgument.ValueArgument value) {
            return value.value().isNull();
        }
        if (argument instanceof FunctionArgument.EvaluableArgument nested) {
            return nested.function().get() == null;
        }
        return false;
    }

    private Sql argument(FunctionSignature function, int index, ArgumentType type, FunctionArgument argument) {
        return switch (argument) {
            case FunctionArgument.AttributePath path -> {
                if (type == ArgumentType.INTEGER) {
                    throw unsupportedLength(function);
                }
                var stored = Sql.of(attribute(path.path()), false);
                yield type == ArgumentType.NUMERIC && function instanceof ScalarOperation ? numericGuard(stored) : stored;
            }
            case FunctionArgument.NativeArgument nested -> {
                if (type == ArgumentType.INTEGER
                        && !"LENGTH".equals(nested.function().name().toUpperCase(Locale.ROOT))) {
                    throw unsupportedLength(function);
                }
                yield function instanceof ScalarOperation operation && operation != ScalarOperation.CONCAT
                        ? translate(nested.function()) : function(nested.function());
            }
            return function(nested.function());
        }
        if (argument instanceof FunctionArgument.Literal literal) {
            return constant(function, index, type, literal.value());
        }
        if (argument instanceof FunctionArgument.ValueArgument value) {
            return constant(function, index, type, value.value().get());
        }
        if (argument instanceof FunctionArgument.EvaluableArgument nested) {
            return constant(function, index, type,
                    nested.function().get());
        }
        if (argument instanceof FunctionArgument.NamedParameter parameter) {
            throw new IllegalStateException(
                    "Unbound parameter :" + parameter.name() + " in " + function.name());
        }
        if (argument instanceof FunctionArgument.PositionalParameter parameter) {
            throw new IllegalStateException(
                    "Unbound parameter ?" + parameter.position() + " in " + function.name());
        }
        throw new IllegalStateException("Unexpected " + argument);
    }

    private static UnsupportedOperationException unsupportedLength(FunctionSignature function) {
        return new UnsupportedOperationException("The " + DATABASE + " driver does not support native "
                + function.name() + " with a length that depends on a stored attribute: only a value or LENGTH is "
                + "accepted because a negative length cannot be rejected by the database");
    }

    private Sql constant(FunctionSignature function, int index, ArgumentType type, Object value) {
        if (value != null && !type.accepts(value)) {
            throw new IllegalArgumentException("Invalid argument type for " + function.name() + " at position "
                    + (index + 1) + ": expected " + type + " but found " + value.getClass().getName());
        }
        if (type == ArgumentType.INTEGER && value != null) {
            return Sql.of(Integer.toString(length(function, value)), true);
        }
        if (type == ArgumentType.NUMERIC && function instanceof ScalarOperation && value != null) {
            return parameter(numeric(value));
        }
        return parameter(value);
    }

    private static int length(FunctionSignature function, Object value) {
        if (value instanceof BigInteger big) {
            if (big.signum() < 0) {
                throw negative(function, value);
            }
            return big.bitLength() > 31 ? Integer.MAX_VALUE : big.intValue();
        }
        long number = ((Number) value).longValue();
        if (number < 0) {
            throw negative(function, value);
        }
        return number > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) number;
    }

    private static IllegalArgumentException negative(FunctionSignature function, Object value) {
        return new IllegalArgumentException("Invalid argument value for " + function.name()
                + " at position 2: the length must not be negative but was " + value);
    }

    private static Object numeric(Object value) {
        if (value instanceof BigInteger big) {
            if (big.bitLength() > 63) {
                throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the integer "
                        + value + " because it does not fit in 64 bits");
            }
            return big.longValue();
        }
        return value;
    }

    // a stored value that is not a number, including a JSON null, is rejected by the arithmetic operators
    private static Sql numericGuard(Sql argument) {
        return new Sql(argument.text(), false, argument.params(), List.of(argument.text()
                + " IS OF TYPE (ONLY INTEGER, ONLY LONG, ONLY FLOAT, ONLY DOUBLE, ONLY NUMBER)"));
    }

    private String attribute(String name) {
        if (DefaultOracleNoSQLDocumentManager.ID.equals(name)) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the "
                    + name + " attribute in a native function predicate");
        }
        return table + "." + JSON_FIELD + "." + AbstractQueryBuilder.validateIdentifierPath(name);
    }

    private static Sql parameter(Object value) {
        return new Sql("?", true, List.of(FieldValueConverter.INSTANCE.of(value)));
    }
}
