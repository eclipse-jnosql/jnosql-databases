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
package org.eclipse.jnosql.databases.questdb.communication;

import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.ValueUtil;
import org.eclipse.jnosql.communication.driver.ReferenceTokens;
import org.eclipse.jnosql.communication.function.ArgumentType;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.FunctionSignature;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.eclipse.jnosql.communication.function.ScalarOperation;
import org.eclipse.jnosql.communication.function.StandardFunction;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.CriteriaOperand;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

import static org.eclipse.jnosql.databases.questdb.communication.QuestDBEntityConverter.ID_FIELD;

/**
 * Translates a predicate that has a {@link CriteriaOperand.Function} operand into a QuestDB SQL boolean expression.
 * <p>
 * Supported functions: {@code ABS} as {@code abs}, {@code LOWER} as {@code lower}, {@code UPPER} as {@code upper},
 * {@code LENGTH} as {@code nullif(length(x), -1)}, {@code LEFT} as {@code left} and {@code RIGHT} as {@code right}.
 * Values are bound as positional {@code $n} parameters; a length is bound as an int. Aggregate and window functions
 * are never produced. A length argument that is a stored attribute is rejected because a negative count cannot be
 * rejected by the database.
 * Attribute names go through the converter's identifier quoting and values are never concatenated into the
 * statement as text. The temporal identifier ({@code _id}) is not accepted as a function operand because it is not
 * a string or a number attribute. A null function argument or a null comparison constant is rejected.
 * <p>
 * Scalar operations: an attribute-to-attribute comparison ({@link ReferenceToken}) is a quoted column reference.
 * {@code ADD}, {@code SUBTRACT}, {@code MULTIPLY}, {@code DIVIDE}, {@code NEGATE}, {@code POSITIVE} and
 * {@code CONCAT} are rendered as fully parenthesised expressions ({@code +}, {@code -}, {@code *}, {@code /},
 * unary {@code -}, {@code * 1} and {@code concat}), so the precedence of the database never applies.
 * {@code DIVIDE} requires a non-zero value divisor and a floating point operand because integer division
 * truncates. {@code CONCAT} is evaluated only when every stored operand is not null. {@code LIKE ... ESCAPE} is
 * rejected because QuestDB does not document an escape clause. Arithmetic on a number beyond 64 bits and on a
 * decimal is rejected. The same expressions are the value of a calculated update assignment.
 * The predicate is only a fragment: temporal restrictions, boolean grouping, ordering and limits stay in the
 * existing converter.
 */
final class QuestDBNativeFunction {

    private static final String DATABASE = "QuestDB";

    private final Function<String, String> identifier;
    private final Function<Object, String> binder;

    private QuestDBNativeFunction(Function<String, String> identifier, Function<Object, String> binder) {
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
        return new QuestDBNativeFunction(identifier, binder).predicate(condition);
    }

    /**
     * Converts a calculated assignment value.
     *
     * @param calculated the {@link NativeFunction} or {@link ReferenceToken} assigned to a column
     * @param identifier quotes an attribute name as a column reference
     * @param binder     registers a value and returns the text that references it
     * @return the value expression
     * @throws UnsupportedOperationException when the expression cannot be translated
     */
    static String assignment(Object calculated, Function<String, String> identifier,
                             Function<Object, String> binder) {
        var translator = new QuestDBNativeFunction(identifier, binder);
        return switch (calculated) {
            case ReferenceToken reference -> translator.attribute(reference.value());
            case NativeFunction function -> translator.function(function);
            default -> throw new UnsupportedOperationException("The " + DATABASE + " driver does not support "
                    + "the assignment of " + calculated.getClass().getName());
        };
    }

    /**
     * Lists the attributes that a calculated assignment reads.
     *
     * @param calculated the {@link NativeFunction} or {@link ReferenceToken} assigned to a column
     * @return the stored attribute names
     */
    static Set<String> reads(Object calculated) {
        Set<String> names = new HashSet<>();
        collect(calculated, names);
        return names;
    }

    private static void collect(Object calculated, Set<String> names) {
        if (calculated instanceof ReferenceToken reference) {
            names.add(reference.value());
        } else if (calculated instanceof NativeFunction function) {
            for (var argument : function.arguments()) {
                switch (argument) {
                    case FunctionArgument.AttributePath path -> names.add(path.path());
                    case FunctionArgument.NativeArgument nested -> collect(nested.function(), names);
                    default -> {
                        // values are not stored attributes
                    }
                }
            }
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
            throw likeUnsupported();
        }
        return comparison(" = ", left, right);
    }

    private String comparison(String operator, CriteriaOperand left, CriteriaOperand right) {
        boolean typed = calculated(left) || calculated(right);
        var leftExpression = expression(left, typed);
        var rightExpression = expression(right, typed);
        if (left instanceof CriteriaOperand.Attribute && reference(right)) {
            // QuestDB stores a missing number as a sentinel that compares equal to itself
            return leftExpression + operator + rightExpression + " AND " + leftExpression + " IS NOT NULL AND "
                    + rightExpression + " IS NOT NULL";
        }
        return leftExpression + operator + rightExpression;
    }

    private static boolean reference(CriteriaOperand operand) {
        return operand instanceof CriteriaOperand.Constant constant
                && ReferenceTokens.calculated(constant.value()).isPresent();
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
        return switch (operand) {
            case CriteriaOperand.Attribute attribute -> attribute(attribute.name());
            case CriteriaOperand.Constant constant -> constantExpression(constant, typed);
            case CriteriaOperand.Function function -> function(function.function());
        };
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
            return binder.apply(floating);
        }
        return binder.apply(((Number) number).longValue());
    }

    private static UnsupportedOperationException likeUnsupported() {
        return new UnsupportedOperationException("The " + DATABASE + " driver does not support LIKE ESCAPE "
                + "because QuestDB does not document an escape clause");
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
            throw likeUnsupported();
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
            // QuestDB length() returns -1 for null, so it is converted back to null
            case LENGTH -> "nullif(length(" + text + "), -1)";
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
            case CONCAT -> concat(arguments, rendered);
            case LIKE -> throw likeUnsupported();
        };
    }

    // the result is null when a stored operand is null, whatever the database does with null in concat
    private static String concat(List<FunctionArgument> arguments, String[] rendered) {
        var body = "concat(" + rendered[0] + ", " + rendered[1] + ")";
        var stored = new ArrayList<String>();
        for (int index = 0; index < rendered.length; index++) {
            if (isStored(arguments.get(index))) {
                stored.add((arguments.get(index) instanceof FunctionArgument.NativeArgument
                        ? "(" + rendered[index] + ")" : rendered[index]) + " IS NOT NULL");
            }
        }
        return stored.isEmpty() ? body : "CASE WHEN " + String.join(" AND ", stored) + " THEN " + body + " END";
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
            return nested.function().arguments().stream().anyMatch(QuestDBNativeFunction::floating);
        }
        var value = value(argument);
        return value instanceof Float || value instanceof Double;
    }

    private String argument(FunctionSignature function, int index, ArgumentType type, FunctionArgument argument) {
        return switch (argument) {
            case FunctionArgument.AttributePath path -> {
                if (type == ArgumentType.INTEGER) {
                    throw unsupportedLength(function);
                }
                yield attribute(path.path());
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
            return binder.apply(length(function, value));
        }
        if (type == ArgumentType.NUMERIC && function instanceof ScalarOperation) {
            return numeric(value);
        }
        return binder.apply(value);
    }

    // a length beyond the numeric range of the function returns the whole string, so it is clamped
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
}
