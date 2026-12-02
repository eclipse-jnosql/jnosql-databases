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
package org.eclipse.jnosql.databases.couchbase.communication;

import com.couchbase.client.java.json.JsonObject;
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
import java.util.stream.Collectors;
import java.util.Arrays;

/**
 * Translates a predicate that has a {@link CriteriaOperand.Function} operand into a SQL++ boolean expression.
 * <p>
 * Constants are always bound as named parameters, attribute paths are quoted identifiers and the function structure
 * is kept as nested SQL++ expressions. The semantics follow the shared function contract with these exceptions,
 * which come from SQL++ itself:
 * <ul>
 *     <li>{@code LENGTH}, {@code LEFT} and {@code RIGHT} count Unicode code points. SQL++ {@code LENGTH} and
 *     {@code SUBSTR} work on UTF-8 bytes, so the code points are obtained with {@code SPLIT(value, '')};</li>
 *     <li>a stored attribute that is not a string makes the string functions return null instead of failing;</li>
 *     <li>{@code ABS} does not report an overflow ({@code ABS(Long.MIN_VALUE)} is not rejected);</li>
 *     <li>{@code LOWER} and {@code UPPER} use the SQL++ case mapping, which is simple (one character to one
 *     character): {@code UPPER('ß')} stays {@code 'ß'}.</li>
 * </ul>
 * The scalar operations reuse the same translation:
 * <ul>
 *     <li>an attribute-to-attribute comparison ({@link ReferenceToken}) is a quoted identifier, never a parameter;</li>
 *     <li>{@code ADD}, {@code SUBTRACT}, {@code MULTIPLY}, {@code NEGATE} and {@code POSITIVE} are parenthesized
 *     infix expressions. SQL++ returns null for a non-numeric operand instead of failing, and numbers are IEEE
 *     doubles, so integer values beyond 2^53 and decimals that are not exact doubles are rejected;</li>
 *     <li>{@code DIVIDE} is only accepted with a fractional ({@code Double} or {@code BigDecimal}) operand and a
 *     non-zero divisor value, because SQL++ divides integers as doubles and returns null when dividing by
 *     zero;</li>
 *     <li>{@code CONCAT} is {@code ||};</li>
 *     <li>{@code LIKE ... ESCAPE} binds the pattern and inlines the escape character, which must be values.</li>
 * </ul>
 */
final class N1QLNativeFunction {

    private static final String DATABASE = "Couchbase";

    private final String alias;
    private final JsonObject params;

    private N1QLNativeFunction(String alias, JsonObject params) {
        this.alias = alias;
        this.params = params;
    }

    /**
     * Converts a native predicate.
     *
     * @param condition the native condition
     * @param alias     the alias used to qualify attributes, or {@code null} when attributes are not qualified
     * @param params    the named parameters that receive the constants
     * @return the SQL++ boolean expression, wrapped in parentheses
     * @throws UnsupportedOperationException when the predicate or a function cannot be translated
     */
    static String convert(CriteriaCondition condition, String alias, JsonObject params) {
        return new N1QLNativeFunction(alias, params).predicate(condition);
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
     * Lists the stored attributes read by a calculated assignment.
     *
     * @param content a {@link NativeFunction} or a {@link ReferenceToken}
     * @return the attribute paths
     */
    static List<String> referencedAttributes(Object content) {
        if (content instanceof ReferenceToken reference) {
            return List.of(reference.value());
        }
        if (content instanceof NativeFunction function) {
            return function.arguments().stream().flatMap(argument -> {
                if (argument instanceof FunctionArgument.AttributePath path) {
                    return java.util.stream.Stream.of(path.path());
                }
                if (argument instanceof FunctionArgument.NativeArgument nested) {
                    return referencedAttributes(nested.function()).stream();
                }
                return java.util.stream.Stream.<String>empty();
            }).toList();
        }
        return List.of();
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
        if (left instanceof CriteriaOperand.Function function
                && ScalarOperation.find(function.function().name()).filter(ScalarOperation.LIKE::equals).isPresent()) {
            if (right instanceof CriteriaOperand.Constant constant && Boolean.TRUE.equals(constant.value().get())) {
                return function(function.function(), 0);
            }
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE as a "
                    + "predicate that must be true");
        }
        if (isNull(right)) {
            return expression(left) + " IS NOT VALUED";
        }
        if (isNull(left)) {
            return expression(right) + " IS NOT VALUED";
        }
        return comparison(" = ", left, right);
    }

    private String comparison(String operator, CriteriaOperand left, CriteriaOperand right) {
        var leftExpression = expression(left);
        return leftExpression + operator + expression(right);
    }

    private String like(CriteriaOperand left, CriteriaOperand right) {
        if (left instanceof CriteriaOperand.Function function
                && function.function().signature().map(FunctionSignature::result)
                .filter(result -> result != ResultType.STRING).isPresent()) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support LIKE on the "
                    + "numeric result of native " + function.function().name());
        }
        var leftExpression = expression(left);
        return leftExpression + " LIKE " + parameter(constant(right, "LIKE").value().get());
    }

    private String in(CriteriaOperand left, CriteriaOperand right) {
        var leftExpression = expression(left);
        List<Object> values = ValueUtil.convertToList(constant(right, "IN").value());
        return leftExpression + " IN " + parameter(values);
    }

    private String between(CriteriaOperand left, CriteriaOperand right) {
        var leftExpression = expression(left);
        List<Object> values = ValueUtil.convertToList(constant(right, "BETWEEN").value());
        var lower = parameter(values.get(0));
        var upper = parameter(values.get(1));
        return leftExpression + " BETWEEN " + lower + " AND " + upper;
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

    private String expression(CriteriaOperand operand) {
        if (operand instanceof CriteriaOperand.Attribute attribute) {
            return attribute(attribute.name());
        }
        if (operand instanceof CriteriaOperand.Constant constant) {
            return constantExpression(constant);
        }
        var function = (CriteriaOperand.Function) operand;
        return value(function);
    }

    private String value(CriteriaOperand.Function operand) {
        if (ScalarOperation.find(operand.function().name()).filter(ScalarOperation.LIKE::equals).isPresent()) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE as a "
                    + "predicate that must be true");
        }
        return function(operand.function(), 0);
    }

    private String constantExpression(CriteriaOperand.Constant constant) {
        var calculated = ReferenceTokens.calculated(constant.value());
        if (calculated.isPresent() && calculated.get() instanceof ReferenceToken reference) {
            return attribute(reference.value());
        }
        if (ReferenceTokens.contains(constant.value())) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support an attribute "
                    + "reference inside a collection");
        }
        return parameter(ValueUtil.convert(constant.value()));
    }

    /**
     * Translates the content of a calculated assignment.
     *
     * @param content a {@link NativeFunction} or a {@link ReferenceToken}
     * @return the SQL++ expression
     * @throws UnsupportedOperationException when the content cannot be translated
     */
    String calculated(Object content) {
        if (content instanceof ReferenceToken reference) {
            return attribute(reference.value());
        }
        if (content instanceof NativeFunction function) {
            return function(function, 0);
        }
        throw new UnsupportedOperationException("The " + DATABASE
                    + " driver cannot translate the assignment " + content);
    }

    /**
     * Creates a translator for assignments.
     *
     * @param alias  the alias used to qualify attributes
     * @param params the named parameters that receive the constants
     * @return the translator
     */
    static N1QLNativeFunction of(String alias, JsonObject params) {
        return new N1QLNativeFunction(alias, params);
    }

    private String function(NativeFunction function, int depth) {
        var signature = function.signature().orElseThrow(() -> new UnsupportedOperationException(
                "The " + DATABASE + " driver does not support the native function " + function.name()));
        if (signature instanceof ScalarOperation operation) {
            requireDivision(operation, function.arguments());
        }
        var arguments = function.arguments();
        var types = signature.parameters();
        var rendered = new String[arguments.size()];
        boolean nullResult = false;
        for (int index = 0; index < rendered.length; index++) {
            var argument = arguments.get(index);
            if (isNullConstant(argument)) {
                nullResult = true;
            }
            rendered[index] = signature == ScalarOperation.LIKE && index > 0 ? null
                    : argument(signature, index, types.get(index), argument, depth);
        }
        if (signature == ScalarOperation.LIKE) {
            return likeEscape(rendered[0], arguments, nullResult);
        }
        if (nullResult) {
            return "NULL";
        }
        var text = rendered[0];
        if (signature instanceof ScalarOperation operation) {
            return scalar(operation, rendered);
        }
        return switch ((StandardFunction) signature) {
            case ABS -> "ABS(" + text + ")";
            case LOWER -> "LOWER(" + text + ")";
            case UPPER -> "UPPER(" + text + ")";
            case LENGTH -> "CASE WHEN ISSTRING(" + text + ") THEN ARRAY_LENGTH(SPLIT(" + text + ", '')) END";
            case LEFT -> {
                var bytes = bytes("SPLIT(" + text + ", '')", rendered[1], depth);
                yield "CASE WHEN ISSTRING(" + text + ") THEN IFNULL(SUBSTR(" + text + ", 0, " + bytes + "), '') END";
            }
            case RIGHT -> {
                var bytes = bytes("ARRAY_REVERSE(SPLIT(" + text + ", ''))", rendered[1], depth);
                yield "CASE WHEN ISSTRING(" + text + ") THEN IFNULL(SUBSTR(" + text + ", LENGTH(" + text
                        + ") - " + bytes + "), '') END";
            }
        };
    }

    private static String scalar(ScalarOperation operation, String[] rendered) {
        return switch (operation) {
            case ADD -> "(" + rendered[0] + " + " + rendered[1] + ")";
            case SUBTRACT -> "(" + rendered[0] + " - " + rendered[1] + ")";
            case MULTIPLY -> "(" + rendered[0] + " * " + rendered[1] + ")";
            case DIVIDE -> "(" + rendered[0] + " / " + rendered[1] + ")";
            case NEGATE -> "(-" + rendered[0] + ")";
            case POSITIVE -> "(" + rendered[0] + " * 1)";
            case CONCAT -> "(" + rendered[0] + " || " + rendered[1] + ")";
            case LIKE -> throw new UnsupportedOperationException("LIKE is translated with its escape character");
        };
    }

    private String likeEscape(String input, List<FunctionArgument> arguments, boolean nullResult) {
        var pattern = value(arguments.get(1));
        var escape = value(arguments.get(2));
        if (arguments.get(1) instanceof FunctionArgument.AttributePath
                || arguments.get(1) instanceof FunctionArgument.NativeArgument
                || arguments.get(2) instanceof FunctionArgument.AttributePath
                || arguments.get(2) instanceof FunctionArgument.NativeArgument) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE with a "
                    + "pattern and an escape that are values");
        }
        if (nullResult) {
            return "NULL";
        }
        if (!(pattern instanceof String text) || !(escape instanceof String escapeText)) {
            throw new IllegalArgumentException("Invalid argument type for LIKE: the pattern and the escape must be strings");
        }
        LikeEscape.requireEscape(escapeText);
        LikeEscape.tokenize(text, escapeText);
        var literal = "'" + escapeText.replace("\\", "\\\\").replace("'", "''") + "'";
        return input + " LIKE " + parameter(text) + " ESCAPE " + literal;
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

    // SQL++ divides integers as doubles and returns null for a zero divisor, unlike the shared contract
    private static void requireDivision(ScalarOperation operation, List<FunctionArgument> arguments) {
        if (operation != ScalarOperation.DIVIDE) {
            return;
        }
        var divisor = value(arguments.get(1));
        if (!(divisor instanceof Number number) || isZero(number)) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports DIVIDE by a non-zero "
                    + "value");
        }
        if (!isFractional(arguments.get(0)) && !isFractional(arguments.get(1))) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports DIVIDE when an "
                    + "operand is a Double or BigDecimal value, because SQL++ does not truncate integers");
        }
    }

    private static boolean isZero(Number number) {
        return number instanceof BigDecimal decimal ? decimal.signum() == 0 : number.doubleValue() == 0D;
    }

    private static boolean isFractional(FunctionArgument argument) {
        if (argument instanceof FunctionArgument.NativeArgument nested) {
            return ScalarOperation.find(nested.function().name())
                    .filter(operation -> operation != ScalarOperation.CONCAT && operation != ScalarOperation.LIKE)
                    .isPresent() && nested.function().arguments().stream().anyMatch(N1QLNativeFunction::isFractional);
        }
        var value = value(argument);
        return value instanceof Double || value instanceof BigDecimal;
    }

    // SUBSTR works on UTF-8 bytes: the number of bytes used by the first code points is what is cut
    private static String bytes(String codePoints, String length, int depth) {
        var point = "c" + depth;
        var position = "i" + depth;
        return "IFNULL(ARRAY_SUM(ARRAY LENGTH(" + point + ") FOR " + position + ":" + point + " IN " + codePoints
                + " WHEN " + position + " < " + length + " END), 0)";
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

    private String argument(FunctionSignature function, int index, ArgumentType type,
                            FunctionArgument argument, int depth) {
        if (argument instanceof FunctionArgument.AttributePath path) {
            if (type == ArgumentType.INTEGER) {
                throw unsupportedLength(function);
            }
            return attribute(path.path());
        }
        if (argument instanceof FunctionArgument.NativeArgument nested) {
            if (type == ArgumentType.INTEGER
                    && !"LENGTH".equals(nested.function().name().toUpperCase(Locale.ROOT))) {
                throw unsupportedLength(function);
            }
            return function(nested.function(), depth + 1);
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

    private String constant(FunctionSignature function, int index, ArgumentType type, Object value) {
        if (value != null && !type.accepts(value)) {
            throw new IllegalArgumentException("Invalid argument type for " + function.name() + " at position "
                    + (index + 1) + ": expected " + type + " but found " + value.getClass().getName());
        }
        if (type == ArgumentType.INTEGER && value != null) {
            return parameter(length(function, value));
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

    // Couchbase numbers are IEEE doubles: a value that would lose precision is rejected
    private static Object numeric(Object value) {
        if (value instanceof BigInteger big) {
            if (big.abs().bitLength() > 53) {
                throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the integer "
                        + value + " because it is not exactly representable as a double");
            }
            return big.longValue();
        }
        if (value instanceof Long number && Math.abs(number) > (1L << 53)) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the integer "
                    + value + " because it is not exactly representable as a double");
        }
        if (value instanceof BigDecimal decimal) {
            var number = decimal.doubleValue();
            if (Double.isInfinite(number) || new BigDecimal(number).compareTo(decimal) != 0) {
                throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the decimal "
                        + value + " because it is not exactly representable as a double");
            }
            return number;
        }
        return value;
    }

    private String attribute(String name) {
        var path = Arrays.stream(name.split("\\.", -1))
                .map(part -> "`" + part.replace("`", "``") + "`")
                .collect(Collectors.joining("."));
        return alias == null ? path : alias + "." + path;
    }

    private String parameter(Object value) {
        var name = "$p" + params.getNames().size();
        params.put(name, value);
        return name;
    }
}
