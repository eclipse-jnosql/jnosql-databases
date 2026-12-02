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
package org.eclipse.jnosql.databases.influxdb.communication;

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
import java.util.function.Function;

import static org.eclipse.jnosql.databases.influxdb.communication.InfluxDBEntityConverter.ID_FIELD;

/**
 * Translates a predicate that has a {@link CriteriaOperand.Function} operand into a InfluxDB 3 SQL (Apache DataFusion) boolean expression.
 * <p>
 * Supported functions: {@code ABS} as {@code abs}, {@code LOWER} as {@code lower}, {@code UPPER} as {@code upper},
 * {@code LENGTH} as {@code char_length}, {@code LEFT} as {@code left} and {@code RIGHT} as {@code right}. Values are
 * bound as named query parameters. Influx query languages are not interchangeable: this module sends InfluxDB 3
 * SQL, so no Flux or InfluxQL function is used. A length argument that is a stored attribute is rejected because
 * a negative count would take all but the last characters in DataFusion instead of failing. A bound length is cast
 * to {@code BIGINT} because the client sends a non-negative integer as an unsigned value that {@code left} and
 * {@code right} do not accept.
 * Attribute names go through the converter's identifier quoting and values are never concatenated into the
 * statement as text. The temporal identifier ({@code _id}) is not accepted as a function operand because it is not
 * a string or a number attribute. A null function argument or a null comparison constant is rejected.
 * <p>
 * Scalar operations: an attribute-to-attribute comparison ({@link ReferenceToken}) is a quoted column reference and
 * never a bound string. {@code ADD}, {@code SUBTRACT}, {@code MULTIPLY}, {@code DIVIDE}, {@code NEGATE},
 * {@code POSITIVE} and {@code CONCAT} are rendered as fully parenthesised DataFusion expressions
 * ({@code +}, {@code -}, {@code *}, {@code /}, unary {@code -}, {@code * 1} and {@code ||}). A bound number in
 * a calculation is cast to {@code BIGINT} or {@code DOUBLE} so that its type does not depend on the client's
 * unsigned encoding. {@code DIVIDE} requires a non-zero value divisor and a floating point operand because
 * integer division truncates. {@code LIKE ... ESCAPE} binds an anchored regular expression for the {@code ~}
 * operator, as DataFusion has no reliable escape support, and is only accepted as a predicate that must be true.
 * Arithmetic on a bound number beyond 64 bits and on a decimal is rejected. UPDATE stays unsupported by the manager.
 * The predicate is only a fragment: temporal restrictions, boolean grouping, ordering and limits stay in the
 * existing converter.
 */
final class InfluxDBNativeFunction {

    private static final String DATABASE = "InfluxDB";

    private final Function<String, String> identifier;
    private final Function<Object, String> binder;

    private InfluxDBNativeFunction(Function<String, String> identifier, Function<Object, String> binder) {
        this.identifier = identifier;
        this.binder = binder;
    }

    /**
     * Converts a native predicate.
     *
     * @param condition  the native condition
     * @param identifier quotes an attribute name as a column reference
     * @param binder     registers a value and returns the text that references it
     * @return the boolean expression, wrapped in parentheses
     * @throws UnsupportedOperationException when the predicate or a function cannot be translated
     */
    static String convert(CriteriaCondition condition, Function<String, String> identifier,
                          Function<Object, String> binder) {
        return new InfluxDBNativeFunction(identifier, binder).predicate(condition);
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
            case IN -> in(left, right);
            case BETWEEN -> between(left, right);
            default -> throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the "
                    + type + " condition with a native function operand");
        } + ")";
    }

    private String equality(CriteriaOperand left, CriteriaOperand right) {
        if (left instanceof CriteriaOperand.Function function
                && function.function().signature().filter(ScalarOperation.LIKE::equals).isPresent()) {
            if (right instanceof CriteriaOperand.Constant constant && Boolean.TRUE.equals(constant.value().get())) {
                return likeEscape(function.function());
            }
            throw likeOnly();
        }
        return comparison(" = ", left, right);
    }

    private String comparison(String operator, CriteriaOperand left, CriteriaOperand right) {
        boolean typed = calculated(left) || calculated(right);
        return expression(left, typed) + operator + expression(right, typed);
    }

    private String in(CriteriaOperand left, CriteriaOperand right) {
        boolean typed = calculated(left);
        var expression = expression(left, typed);
        List<Object> values = ValueUtil.convertToList(constant(right, "IN").value());
        if (values.isEmpty()) {
            throw new IllegalArgumentException("IN requires at least one value");
        }
        return expression + " IN (" + String.join(", ", values.stream()
                .map(value -> bindComparison(value, typed)).toList()) + ")";
    }

    private String between(CriteriaOperand left, CriteriaOperand right) {
        boolean typed = calculated(left);
        var expression = expression(left, typed);
        List<Object> values = ValueUtil.convertToList(constant(right, "BETWEEN").value());
        if (values.size() != 2) {
            throw new IllegalArgumentException("BETWEEN requires exactly two values");
        }
        return expression + " BETWEEN " + bindComparison(values.get(0), typed) + " AND "
                + bindComparison(values.get(1), typed);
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

    // a comparison with a calculation binds its numbers with an explicit type
    private static boolean calculated(CriteriaOperand operand) {
        return operand instanceof CriteriaOperand.Function function && calculated(function.function());
    }

    private static boolean calculated(NativeFunction function) {
        return function.signature().filter(ScalarOperation.class::isInstance).isPresent()
                || function.arguments().stream().anyMatch(argument ->
                argument instanceof FunctionArgument.NativeArgument nested && calculated(nested.function()));
    }

    private String bindComparison(Object value, boolean typed) {
        if (value == null) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support comparing a "
                    + "native function with null");
        }
        return typed && value instanceof Number ? numeric(value) : binder.apply(value);
    }

    private String expression(CriteriaOperand operand, boolean typed) {
        if (operand instanceof CriteriaOperand.Attribute attribute) {
            return attribute(attribute.name());
        }
        if (operand instanceof CriteriaOperand.Constant constant) {
            return constantExpression(constant, typed);
        }
        var function = (CriteriaOperand.Function) operand;
        return function(function.function());
    }

    private String constantExpression(CriteriaOperand.Constant constant, boolean typed) {
        var calculated = ReferenceTokens.calculated(constant.value());
        if (calculated.isPresent() && calculated.get() instanceof ReferenceToken reference) {
            return attribute(reference.value());
        }
        if (calculated.isPresent() || ReferenceTokens.contains(constant.value())) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support an attribute "
                    + "reference inside a collection or a function used as a value");
        }
        return bindComparison(ValueUtil.convert(constant.value()), typed);
    }

    private String numeric(Object value) {
        Object number = value;
        if (number instanceof BigInteger big) {
            if (big.bitLength() > 63) {
                throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the integer "
                        + value + " because it does not fit in 64 bits");
            }
            number = big.longValue();
        }
        if (number instanceof BigDecimal) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support a decimal "
                    + "number in a calculation because its precision cannot be preserved");
        }
        if (number instanceof Float || number instanceof Double) {
            double floating = number instanceof Float real ? Double.parseDouble(real.toString())
                    : (Double) number;
            if (!Double.isFinite(floating)) {
                throw new UnsupportedOperationException("The " + DATABASE + " driver does not support " + value);
            }
            return "CAST(" + binder.apply(floating) + " AS DOUBLE)";
        }
        return "CAST(" + binder.apply(((Number) number).longValue()) + " AS BIGINT)";
    }

    private static UnsupportedOperationException likeOnly() {
        return new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE as a "
                + "predicate that must be true");
    }

    private String likeEscape(NativeFunction function) {
        var arguments = function.arguments();
        var input = arguments.get(0);
        if (!(input instanceof FunctionArgument.AttributePath || input instanceof FunctionArgument.NativeArgument)
                || isStored(arguments.get(1)) || isStored(arguments.get(2))) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE on a "
                    + "stored attribute or a native function with a pattern and an escape that are values");
        }
        if (input instanceof FunctionArgument.NativeArgument nested && nested.function().signature()
                .map(FunctionSignature::result).filter(result -> result != ResultType.STRING).isPresent()) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support LIKE on the "
                    + "numeric result of native " + nested.function().name());
        }
        var pattern = value(arguments.get(1));
        var escape = value(arguments.get(2));
        if (pattern == null || escape == null) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support LIKE ESCAPE with "
                    + "a null pattern or escape");
        }
        if (!(pattern instanceof String text) || !(escape instanceof String escapeText)) {
            throw new IllegalArgumentException("Invalid argument type for LIKE: the pattern and the escape must be "
                    + "strings");
        }
        var regex = new StringBuilder("(?s)\\A");
        for (var token : LikeEscape.tokenize(text, escapeText)) {
            switch (token.kind()) {
                case ONE -> regex.append('.');
                case MANY -> regex.append(".*");
                case LITERAL -> {
                    if ("\\.+*?()|[]{}^$#&-~".indexOf(token.codePoint()) >= 0) {
                        regex.append('\\');
                    }
                    regex.appendCodePoint(token.codePoint());
                }
                default -> throw new IllegalStateException("Unknown token " + token);
            }
        }
        regex.append("\\z");
        var stored = argument(ScalarOperation.LIKE, 0, ArgumentType.STRING, input);
        return stored + " ~ " + binder.apply(regex.toString());
    }

    private static boolean isStored(FunctionArgument argument) {
        return argument instanceof FunctionArgument.AttributePath || argument instanceof FunctionArgument.NativeArgument;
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

    private String attribute(String name) {
        if (ID_FIELD.equals(name)) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the "
                    + name + " attribute in a native function predicate");
        }
        return identifier.apply(name);
    }

    private String function(NativeFunction function) {
        var signature = function.signature().orElseThrow(() -> new UnsupportedOperationException(
                "The " + DATABASE + " driver does not support the native function " + function.name()));
        if (signature == ScalarOperation.LIKE) {
            throw likeOnly();
        }
        var arguments = function.arguments();
        var types = signature.parameters();
        var rendered = new String[arguments.size()];
        for (int index = 0; index < rendered.length; index++) {
            rendered[index] = argument(signature, index, types.get(index), arguments.get(index));
        }
        var text = rendered[0];
        if (signature instanceof ScalarOperation operation) {
            return scalar(operation, arguments, rendered);
        }
        return switch ((StandardFunction) signature) {
            case ABS -> "abs(" + text + ")";
            case LOWER -> "lower(" + text + ")";
            case UPPER -> "upper(" + text + ")";
            case LENGTH -> "char_length(" + text + ")";
            case LEFT -> "left(" + text + ", " + rendered[1] + ")";
            case RIGHT -> "right(" + text + ", " + rendered[1] + ")";
        };
    }

    private static String scalar(ScalarOperation operation, List<FunctionArgument> arguments, String[] rendered) {
        return switch (operation) {
            case ADD -> "(" + rendered[0] + " + " + rendered[1] + ")";
            case SUBTRACT -> "(" + rendered[0] + " - " + rendered[1] + ")";
            case MULTIPLY -> "(" + rendered[0] + " * " + rendered[1] + ")";
            case DIVIDE -> {
                requireSafeDivision(arguments);
                yield "(" + rendered[0] + " / " + rendered[1] + ")";
            }
            case NEGATE -> "(-" + rendered[0] + ")";
            case POSITIVE -> "(" + rendered[0] + " * 1)";
            case CONCAT -> "(" + rendered[0] + " || " + rendered[1] + ")";
            case LIKE -> throw likeOnly();
        };
    }

    // integer division truncates and a zero divisor fails, so the division needs a floating point operand and a
    // divisor that is a non-zero value
    private static void requireSafeDivision(List<FunctionArgument> arguments) {
        var divisor = value(arguments.get(1));
        if (isStored(arguments.get(1)) || !(divisor instanceof Number number)) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports DIVIDE by a numeric "
                    + "value because a stored divisor can be zero");
        }
        if (new BigDecimal(number.toString()).signum() == 0) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support a division by "
                    + "zero because the database fails instead of returning a value");
        }
        if (!floating(arguments.get(0)) && !floating(arguments.get(1))) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports DIVIDE with a "
                    + "floating point operand because integer division truncates");
        }
    }

    private static boolean floating(FunctionArgument argument) {
        if (argument instanceof FunctionArgument.NativeArgument nested) {
            return nested.function().arguments().stream().anyMatch(InfluxDBNativeFunction::floating);
        }
        var value = value(argument);
        return value instanceof Float || value instanceof Double;
    }

    private String argument(FunctionSignature function, int index, ArgumentType type, FunctionArgument argument) {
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

    private String constant(FunctionSignature function, int index, ArgumentType type, Object value) {
        if (value == null) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support a null argument "
                    + "in native " + function.name());
        }
        if (!type.accepts(value)) {
            throw new IllegalArgumentException("Invalid argument type for " + function.name() + " at position "
                    + (index + 1) + ": expected " + type + " but found " + value.getClass().getName());
        }
        if (type == ArgumentType.INTEGER) {
            return "CAST(" + binder.apply(length(function, value)) + " AS BIGINT)";
        }
        if (type == ArgumentType.NUMERIC && function instanceof ScalarOperation) {
            return numeric(value);
        }
        return binder.apply(value);
    }

    // a length beyond the numeric range of the function returns the whole string, so it is clamped
    private static long length(FunctionSignature function, Object value) {
        if (value instanceof BigInteger big) {
            if (big.signum() < 0) {
                throw negative(function, value);
            }
            return big.bitLength() > 63 ? Long.MAX_VALUE : big.longValue();
        }
        long number = ((Number) value).longValue();
        if (number < 0) {
            throw negative(function, value);
        }
        return number;
    }

    private static IllegalArgumentException negative(FunctionSignature function, Object value) {
        return new IllegalArgumentException("Invalid argument value for " + function.name()
                + " at position 2: the length must not be negative but was " + value);
    }
}
