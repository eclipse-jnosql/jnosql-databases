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
package org.eclipse.jnosql.databases.arangodb.communication;

import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.ValueUtil;
import org.eclipse.jnosql.communication.driver.LikeEscape;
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

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Translates a predicate that has a {@link CriteriaOperand.Function} operand into an AQL boolean expression.
 * <p>
 * Constants are always bound as AQL bind variables, attributes are validated identifiers and the function
 * structure is kept as nested AQL function calls. AQL casts {@code null} and non-matching values silently
 * ({@code UPPER(null)} is {@code ""} and {@code ABS(null)} is {@code 0}), so every function applied to a stored
 * attribute or to another function result is guarded with {@code IS_STRING} or {@code IS_NUMBER} and yields
 * {@code null} otherwise, which matches the shared null propagation contract.
 * <p>
 * Unicode character counting of {@code CHAR_LENGTH}, {@code LEFT} and {@code RIGHT}, the Unicode case mapping of
 * {@code LOWER} and {@code UPPER}, the behaviour of {@code LEFT} and {@code RIGHT} with a length greater than the
 * string and the lack of an overflow error in {@code ABS} are provided by ArangoDB and require integration
 * verification.
 * <p>
 * The scalar operations reuse the same guards:
 * <ul>
 *     <li>an attribute-to-attribute comparison ({@link ReferenceToken}) is a validated attribute path, never a bind
 *     variable, and also excludes null operands from equality;</li>
 *     <li>{@code ADD}, {@code SUBTRACT}, {@code MULTIPLY}, {@code DIVIDE}, {@code NEGATE} and {@code POSITIVE} are
 *     AQL operators guarded with {@code IS_NUMBER}, because AQL casts null and strings to numbers silently.
 *     AQL numbers are IEEE doubles, so integers beyond 2^53 and inexact decimals are rejected, and
 *     {@code DIVIDE} is only accepted with a fractional operand and a non-zero value divisor, because AQL does
 *     not truncate integers and a division by zero is a warning that yields null;</li>
 *     <li>{@code CONCAT} is {@code CONCAT()} guarded with {@code IS_STRING}, because it treats null as an empty
 *     string;</li>
 *     <li>{@code LIKE ... ESCAPE} binds an AQL pattern where the wildcards are {@code %} and {@code _} and every
 *     literal is escaped with a backslash, so the pattern and the escape must be values;</li>
 *     <li>a calculated {@code UPDATE} assignment is an AQL expression evaluated against the stored document, so
 *     an assignment never reads the result of another assignment of the same statement.</li>
 * </ul>
 */
final class ArangoNativeFunction {

    private static final String DATABASE = "ArangoDB";
    private static final String PARAMETER = "nf";

    private final char entity;
    private final Map<String, Object> params;

    private ArangoNativeFunction(char entity, Map<String, Object> params) {
        this.entity = entity;
        this.params = params;
    }

    /**
     * Converts a native predicate.
     *
     * @param condition the native condition
     * @param entity    the alias of the iterated document
     * @param params    the bind variables that receive the constants
     * @return the AQL boolean expression, wrapped in parentheses
     * @throws UnsupportedOperationException when the predicate or a function cannot be translated
     */
    static String convert(CriteriaCondition condition, char entity, Map<String, Object> params) {
        return new ArangoNativeFunction(entity, params).predicate(condition);
    }

    /**
     * An AQL expression. A constant is a bind variable that is neither null nor of an unexpected type,
     * every other expression may be null or of another type and must be guarded.
     */
    private record Expression(String text, boolean constant) {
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

    /**
     * Converts a calculated assignment of an UPDATE into an AQL expression.
     *
     * @param calculated the {@link NativeFunction} or {@link ReferenceToken} of the assignment
     * @param entity     the alias of the updated document
     * @param params     the bind variables that receive the constants
     * @return the AQL expression
     * @throws UnsupportedOperationException when the expression cannot be translated
     */
    static String assignment(Object calculated, char entity, Map<String, Object> params) {
        var translator = new ArangoNativeFunction(entity, params);
        if (calculated instanceof ReferenceToken reference) {
            return translator.attribute(reference.value());
        }
        var function = (NativeFunction) calculated;
        if (isLike(function)) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support a LIKE "
                    + "expression as an assignment");
        }
        return translator.function(function).text();
    }

    private static boolean isLike(NativeFunction function) {
        return function.signature().filter(ScalarOperation.LIKE::equals).isPresent();
    }

    private String predicate(CriteriaCondition condition) {
        var left = condition.leftOperand();
        var right = condition.rightOperand();
        Condition type = condition.condition();
        return "(" + switch (type) {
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
        } + ")";
    }

    private String equality(CriteriaOperand left, CriteriaOperand right) {
        if (left instanceof CriteriaOperand.Function function && isLike(function.function())) {
            if (right instanceof CriteriaOperand.Constant constant && Boolean.TRUE.equals(constant.value().get())) {
                return function(function.function()).text();
            }
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE as a "
                    + "predicate that must be true");
        }
        return comparison(" == ", left, right);
    }

    private String comparison(String operator, CriteriaOperand left, CriteriaOperand right) {
        var leftExpression = expression(left);
        var rightExpression = expression(right);
        var text = leftExpression.text() + operator + rightExpression.text();
        if (" == ".equals(operator) && !isReference(right)) {
            return text;
        }
        // AQL sorts null before every other value and null == null, so the null operands must be excluded explicitly
        var nullChecks = Stream.of(leftExpression, rightExpression)
                .filter(expression -> !expression.constant())
                .map(expression -> expression.text() + " != null")
                .collect(Collectors.joining(" AND "));
        return nullChecks.isEmpty() ? text : text + " AND " + nullChecks;
    }

    private boolean isReference(CriteriaOperand operand) {
        return operand instanceof CriteriaOperand.Constant constant
                && ReferenceTokens.calculated(constant.value()).filter(ReferenceToken.class::isInstance).isPresent();
    }

    private String like(CriteriaOperand left, CriteriaOperand right) {
        if (left instanceof CriteriaOperand.Function function
                && function.function().signature().map(FunctionSignature::result)
                .filter(result -> result != ResultType.STRING).isPresent()) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support LIKE on the "
                    + "numeric result of native " + function.function().name());
        }
        var leftExpression = expression(left);
        return leftExpression.text() + " LIKE " + bind(ValueUtil.convert(constant(right, "LIKE").value(),
                ArangoDBValueWriteDecorator.ARANGO_DB_VALUE_WRITER));
    }

    private String in(CriteriaOperand left, CriteriaOperand right) {
        var leftExpression = expression(left);
        return leftExpression.text() + " IN " + bind(ValueUtil.convertToList(constant(right, "IN").value(),
                ArangoDBValueWriteDecorator.ARANGO_DB_VALUE_WRITER));
    }

    private String between(CriteriaOperand left, CriteriaOperand right) {
        var leftExpression = expression(left).text();
        List<Object> values = ValueUtil.convertToList(constant(right, "BETWEEN").value(),
                ArangoDBValueWriteDecorator.ARANGO_DB_VALUE_WRITER);
        return leftExpression + " >= " + bind(values.get(0)) + " AND " + leftExpression + " <= "
                + bind(values.get(1));
    }

    private static CriteriaOperand.Constant constant(CriteriaOperand operand, String predicate) {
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

    private Expression expression(CriteriaOperand operand) {
        if (operand instanceof CriteriaOperand.Attribute attribute) {
            return new Expression(attribute(attribute.name()), false);
        }
        if (operand instanceof CriteriaOperand.Constant constant) {
            return constantExpression(constant);
        }
        var function = (CriteriaOperand.Function) operand;
        return value(function);
    }

    private Expression value(CriteriaOperand.Function operand) {
        if (isLike(operand.function())) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE as a "
                    + "predicate that must be true");
        }
        return function(operand.function());
    }

    private Expression constantExpression(CriteriaOperand.Constant constant) {
        var calculated = ReferenceTokens.calculated(constant.value());
        if (calculated.isPresent() && calculated.get() instanceof ReferenceToken reference) {
            return new Expression(attribute(reference.value()), false);
        }
        if (ReferenceTokens.contains(constant.value())) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support an attribute "
                    + "reference inside a collection");
        }
        return new Expression(bind(ValueUtil.convert(constant.value(),
                ArangoDBValueWriteDecorator.ARANGO_DB_VALUE_WRITER)), true);
    }

    private Expression function(NativeFunction function) {
        var standard = function.signature().orElseThrow(() -> new UnsupportedOperationException(
                "The " + DATABASE + " driver does not support the native function " + function.name()));
        if (standard == ScalarOperation.LIKE) {
            return likeEscape(function);
        }
        var arguments = function.arguments();
        var types = standard.parameters();
        var rendered = new Expression[arguments.size()];
        boolean nullResult = false;
        for (int index = 0; index < rendered.length; index++) {
            var argument = arguments.get(index);
            nullResult |= isNullConstant(argument);
            rendered[index] = nullResult ? null : argument(standard, index, types.get(index), argument);
        }
        if (nullResult) {
            return new Expression("null", false);
        }
        var text = rendered[0];
        if (standard instanceof ScalarOperation operation) {
            return scalar(operation, arguments, rendered);
        }
        return switch ((StandardFunction) standard) {
            case ABS -> guarded("IS_NUMBER", text, "ABS(" + text.text() + ")");
            case LENGTH -> guarded("IS_STRING", text, "CHAR_LENGTH(" + text.text() + ")");
            case LOWER -> guarded("IS_STRING", text, "LOWER(" + text.text() + ")");
            case UPPER -> guarded("IS_STRING", text, "UPPER(" + text.text() + ")");
            case LEFT -> guarded("IS_STRING", text, rendered[1], "LEFT(" + text.text() + ", " + rendered[1].text() + ")");
            case RIGHT -> guarded("IS_STRING", text, rendered[1], "RIGHT(" + text.text() + ", " + rendered[1].text() + ")");
        };
    }

    private Expression scalar(ScalarOperation operation, List<FunctionArgument> arguments, Expression[] rendered) {
        if (operation == ScalarOperation.DIVIDE) {
            requireDivision(arguments);
        }
        var operands = List.of(rendered);
        return switch (operation) {
            case ADD -> guardedAll("IS_NUMBER", operands, "(" + rendered[0].text() + " + " + rendered[1].text() + ")");
            case SUBTRACT -> guardedAll("IS_NUMBER", operands, "(" + rendered[0].text() + " - " + rendered[1].text() + ")");
            case MULTIPLY -> guardedAll("IS_NUMBER", operands, "(" + rendered[0].text() + " * " + rendered[1].text() + ")");
            case DIVIDE -> guardedAll("IS_NUMBER", operands, "(" + rendered[0].text() + " / " + rendered[1].text() + ")");
            case NEGATE -> guardedAll("IS_NUMBER", operands, "(-" + rendered[0].text() + ")");
            case POSITIVE -> guardedAll("IS_NUMBER", operands, rendered[0].text());
            case CONCAT -> guardedAll("IS_STRING", operands, "CONCAT(" + rendered[0].text() + ", " + rendered[1].text() + ")");
            case LIKE -> throw new UnsupportedOperationException("LIKE is translated with its escape character");
        };
    }

    private static Expression guardedAll(String check, List<Expression> operands, String call) {
        var conditions = operands.stream().filter(operand -> !operand.constant())
                .map(operand -> check + "(" + operand.text() + ")").toList();
        if (conditions.isEmpty()) {
            return new Expression(call, false);
        }
        return new Expression("(" + String.join(" AND ", conditions) + " ? " + call + " : null)", false);
    }

    // AQL does not truncate integers and reports a division by zero as a warning that yields null
    private static void requireDivision(List<FunctionArgument> arguments) {
        if (!(value(arguments.get(1)) instanceof Number divisor) || isZero(divisor)) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports DIVIDE by a non-zero "
                    + "value");
        }
        if (!isFractional(arguments.get(0)) && !isFractional(arguments.get(1))) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports DIVIDE when an "
                    + "operand is a Double or BigDecimal value, because AQL does not truncate integers");
        }
    }

    private static boolean isZero(Number number) {
        return number instanceof BigDecimal decimal ? decimal.signum() == 0 : number.doubleValue() == 0D;
    }

    private static boolean isFractional(FunctionArgument argument) {
        if (argument instanceof FunctionArgument.NativeArgument nested) {
            return ScalarOperation.find(nested.function().name())
                    .filter(operation -> operation != ScalarOperation.CONCAT && operation != ScalarOperation.LIKE)
                    .isPresent() && nested.function().arguments().stream().anyMatch(ArangoNativeFunction::isFractional);
        }
        var value = value(argument);
        return value instanceof Double || value instanceof BigDecimal;
    }

    private static Object value(FunctionArgument argument) {
        if (argument instanceof FunctionArgument.Literal literal) {
            return literal.value();
        }
        if (argument instanceof FunctionArgument.ValueArgument value) {
            return value.value().get();
        }
        if (argument instanceof FunctionArgument.EvaluableArgument nested) {
            return nested.function().get();
        }
        return null;
    }

    private Expression likeEscape(NativeFunction function) {
        var arguments = function.arguments();
        if (isStored(arguments.get(1)) || isStored(arguments.get(2))) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE with a "
                    + "pattern and an escape that are values");
        }
        var pattern = value(arguments.get(1));
        var escape = value(arguments.get(2));
        if (isNullConstant(arguments.get(0)) || pattern == null || escape == null) {
            return new Expression("null", false);
        }
        if (!(pattern instanceof String text) || !(escape instanceof String escapeText)) {
            throw new IllegalArgumentException("Invalid argument type for LIKE: the pattern and the escape must be strings");
        }
        var input = argument(ScalarOperation.LIKE, 0, ArgumentType.STRING, arguments.get(0));
        var like = input.text() + " LIKE " + bind(likePattern(text, escapeText));
        return guardedAll("IS_STRING", List.of(input), "(" + like + ")");
    }

    private static boolean isStored(FunctionArgument argument) {
        return argument instanceof FunctionArgument.AttributePath || argument instanceof FunctionArgument.NativeArgument;
    }

    // in an AQL pattern the wildcards are % and _ and a backslash escapes a wildcard or a backslash
    private static String likePattern(String pattern, String escape) {
        LikeEscape.requireEscape(escape);
        var out = new StringBuilder();
        for (var token : LikeEscape.tokenize(pattern, escape)) {
            out.append(switch (token.kind()) {
                case ONE -> "_";
                case MANY -> "%";
                case LITERAL -> literal(token.codePoint());
            });
        }
        return out.toString();
    }

    private static String literal(int codePoint) {
        var text = new String(Character.toChars(codePoint));
        return codePoint == '%' || codePoint == '_' || codePoint == '\\' ? "\\" + text : text;
    }

    private static Expression guarded(String check, Expression argument, String call) {
        return guarded(check, argument, null, call);
    }

    private static Expression guarded(String check, Expression argument, Expression length, String call) {
        var conditions = new java.util.ArrayList<String>();
        if (!argument.constant()) {
            conditions.add(check + "(" + argument.text() + ")");
        }
        if (length != null && !length.constant()) {
            conditions.add(length.text() + " != null");
        }
        if (conditions.isEmpty()) {
            return new Expression(call, false);
        }
        return new Expression("(" + String.join(" AND ", conditions) + " ? " + call + " : null)", false);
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

    private Expression argument(FunctionSignature function, int index, ArgumentType type, FunctionArgument argument) {
        if (argument instanceof FunctionArgument.AttributePath path) {
            if (type == ArgumentType.INTEGER) {
                throw unsupportedLength(function);
            }
            return new Expression(attribute(path.path()), false);
        }
        if (argument instanceof FunctionArgument.NativeArgument nested) {
            if (type == ArgumentType.INTEGER
                    && !"LENGTH".equals(nested.function().name().toUpperCase(Locale.ROOT))) {
                throw unsupportedLength(function);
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

    private Expression constant(FunctionSignature function, int index, ArgumentType type, Object value) {
        if (!type.accepts(value)) {
            throw new IllegalArgumentException("Invalid argument type for " + function.name() + " at position "
                    + (index + 1) + ": expected " + type + " but found " + value.getClass().getName());
        }
        if (type == ArgumentType.INTEGER) {
            return new Expression(bind(length(function, value)), true);
        }
        if (type == ArgumentType.NUMERIC && function instanceof ScalarOperation) {
            return new Expression(bind(numeric(value)), true);
        }
        return new Expression(bind(value), true);
    }

    // AQL numbers are IEEE doubles: a value that would lose precision is rejected
    private static Object numeric(Object value) {
        if (value instanceof BigInteger big) {
            if (big.abs().bitLength() > 53) {
                throw inexact(value);
            }
            return big.longValue();
        }
        if (value instanceof Long number && Math.abs(number) > (1L << 53)) {
            throw inexact(value);
        }
        if (value instanceof BigDecimal decimal) {
            var number = decimal.doubleValue();
            if (Double.isInfinite(number) || new BigDecimal(number).compareTo(decimal) != 0) {
                throw inexact(value);
            }
            return number;
        }
        return value;
    }

    private static UnsupportedOperationException inexact(Object value) {
        return new UnsupportedOperationException("The " + DATABASE + " driver does not support the number "
                + value + " because it is not exactly representable as a double");
    }

    private static Object length(FunctionSignature function, Object value) {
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

    private String attribute(String name) {
        QueryAQLConverter.identifier(name);
        return entity + "." + name;
    }

    private String bind(Object value) {
        var name = PARAMETER;
        int counter = 1;
        while (params.containsKey(name)) {
            name = PARAMETER + '_' + counter++;
        }
        params.put(name, value);
        return "@" + name;
    }
}
