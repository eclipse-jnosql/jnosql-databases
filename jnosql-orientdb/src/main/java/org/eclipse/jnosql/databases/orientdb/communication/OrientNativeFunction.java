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
package org.eclipse.jnosql.databases.orientdb.communication;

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

import java.math.BigInteger;
import java.util.List;

import static org.eclipse.jnosql.databases.orientdb.communication.OrientDBConverter.ID_FIELD;
import static org.eclipse.jnosql.databases.orientdb.communication.OrientDBConverter.RID_FIELD;

/**
 * Translates a predicate that has a {@link CriteriaOperand.Function} operand into an OrientDB SQL boolean
 * expression.
 * <p>
 * Constants are always bound as positional parameters and attributes are validated identifiers. OrientDB
 * implements {@code ABS} as the {@code abs()} function and {@code LOWER} and {@code UPPER} as the
 * {@code toLowerCase()} and {@code toUpperCase()} methods of the attribute.
 * <p>
 * {@code LENGTH}, {@code LEFT} and {@code RIGHT} are rejected. Their OrientDB counterparts ({@code length()},
 * {@code substring()} and {@code right()}) work with UTF-16 code units instead of Unicode code points, so they
 * split surrogate pairs, and {@code length()} of a missing value is {@code 0} instead of null, which would make
 * {@code LENGTH(name) = 0} match a null attribute. {@code LEFT} is also not a SQL method of OrientDB.
 * <p>
 * The values below are provided by OrientDB and require integration verification: a stored value that is not
 * a string is converted with {@code toString()} by the case methods, a stored value that is not a number makes
 * {@code abs()} fail on the server, {@code abs()} does not report the overflow of the minimum integer, and
 * {@code toLowerCase()} uses the default locale of the server.
 * <p>
 * The scalar operations are translated only where OrientDB matches the function contract:
 * <ul>
 *     <li>an attribute-to-attribute comparison ({@link ReferenceToken}) is a validated attribute path, never a
 *     parameter;</li>
 *     <li>{@code MULTIPLY}, {@code DIVIDE}, {@code NEGATE} and {@code POSITIVE} use the {@code *} and {@code /}
 *     operators, which return null when an operand is null. {@code NEGATE} and {@code POSITIVE} multiply by the
 *     bound value -1 or 1. {@code DIVIDE} is only accepted with a {@code Double} operand and a non-zero value
 *     divisor, because OrientDB returns a fractional result for an inexact integer division, rounds a
 *     {@code BigDecimal} quotient to the scale of the dividend and fails on an integer division by zero. Integer
 *     overflow wraps silently;</li>
 *     <li>{@code ADD}, {@code SUBTRACT} and {@code CONCAT} are rejected, because the {@code +} and {@code -}
 *     operators of OrientDB treat a null operand as the identity instead of propagating the null;</li>
 *     <li>{@code LIKE ... ESCAPE} uses the {@code matches} operator with a bound regular expression built by the
 *     driver, so the pattern and the escape must be values;</li>
 *     <li>calculated {@code UPDATE} assignments are not supported, see {@code DefaultOrientDBDocumentManager}.</li>
 * </ul>
 */
final class OrientNativeFunction {

    private static final String DATABASE = "OrientDB";

    private final List<Object> params;

    private OrientNativeFunction(List<Object> params) {
        this.params = params;
    }

    /**
     * Converts a native predicate.
     *
     * @param condition the native condition
     * @param params    the positional parameters that receive the constants, in order of appearance
     * @return the SQL boolean expression, wrapped in parentheses
     * @throws UnsupportedOperationException when the predicate or a function cannot be translated
     */
    static String convert(CriteriaCondition condition, List<Object> params) {
        return new OrientNativeFunction(params).predicate(condition);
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
            default -> throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the "
                    + type + " condition with a native function operand");
        } + ")";
    }

    private String equality(CriteriaOperand left, CriteriaOperand right) {
        if (left instanceof CriteriaOperand.Function function && isLike(function.function())) {
            if (right instanceof CriteriaOperand.Constant constant && Boolean.TRUE.equals(constant.value().get())) {
                return function(function.function());
            }
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE as a "
                    + "predicate that must be true");
        }
        if (isNull(right)) {
            return expression(left) + " IS NULL";
        }
        if (isNull(left)) {
            return expression(right) + " IS NULL";
        }
        return comparison(" = ", left, right);
    }

    private String comparison(String operator, CriteriaOperand left, CriteriaOperand right) {
        var leftExpression = expression(left);
        var rightExpression = expression(right);
        if (left instanceof CriteriaOperand.Attribute && reference(right)) {
            // OrientDB evaluates two null values as ordered equal, so both attributes must have a value
            return leftExpression + operator + rightExpression + " AND " + leftExpression + " IS NOT NULL AND "
                    + rightExpression + " IS NOT NULL";
        }
        return leftExpression + operator + rightExpression;
    }

    private static boolean reference(CriteriaOperand operand) {
        return operand instanceof CriteriaOperand.Constant constant
                && ReferenceTokens.calculated(constant.value()).isPresent();
    }

    private String like(CriteriaOperand left, CriteriaOperand right) {
        if (left instanceof CriteriaOperand.Function function
                && function.function().signature().map(FunctionSignature::result)
                .filter(result -> result != ResultType.STRING).isPresent()) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support LIKE on the "
                    + "numeric result of native " + function.function().name());
        }
        var leftExpression = expression(left);
        return leftExpression + " LIKE " + parameter(ValueUtil.convert(constant(right, "LIKE").value()));
    }

    private String in(CriteriaOperand left, CriteriaOperand right) {
        var leftExpression = expression(left);
        return leftExpression + " IN " + parameter(ValueUtil.convertToList(constant(right, "IN").value()));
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
        if (isLike(operand.function())) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE as a "
                    + "predicate that must be true");
        }
        return function(operand.function());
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

    private String function(NativeFunction function) {
        var signature = function.signature().orElseThrow(() -> new UnsupportedOperationException(
                "The " + DATABASE + " driver does not support the native function " + function.name()));
        if (signature instanceof ScalarOperation operation) {
            return scalar(operation, function.arguments());
        }
        var standard = (StandardFunction) signature;
        return switch (standard) {
            case ABS -> "abs(" + argument(standard, function.arguments().get(0)) + ")";
            case LOWER -> argument(standard, function.arguments().get(0)) + ".toLowerCase()";
            case UPPER -> argument(standard, function.arguments().get(0)) + ".toUpperCase()";
            case LENGTH, LEFT, RIGHT -> throw new UnsupportedOperationException("The " + DATABASE
                    + " driver does not support the native function " + standard.name()
                    + ": OrientDB counts UTF-16 code units and returns 0 for a null length, which differs from "
                    + "the Unicode code point and null semantics of the function contract");
        };
    }

    private String scalar(ScalarOperation operation, List<FunctionArgument> arguments) {
        return switch (operation) {
            case MULTIPLY -> "(" + operand(operation, 0, arguments) + " * " + operand(operation, 1, arguments) + ")";
            case DIVIDE -> divide(arguments);
            case NEGATE -> "(" + operand(operation, 0, arguments) + " * " + parameter(-1L) + ")";
            case POSITIVE -> "(" + operand(operation, 0, arguments) + " * " + parameter(1L) + ")";
            case LIKE -> likeEscape(arguments);
            case ADD, SUBTRACT, CONCAT -> throw new UnsupportedOperationException("The " + DATABASE
                    + " driver does not support the scalar operation " + operation.name()
                    + ": OrientDB treats a null operand of + and - as the identity instead of propagating the null");
        };
    }

    private String divide(List<FunctionArgument> arguments) {
        if (!(value(arguments.get(1)) instanceof Number divisor) || divisor.doubleValue() == 0D) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports DIVIDE by a non-zero "
                    + "value");
        }
        if (!isDouble(arguments.get(0)) && !isDouble(arguments.get(1))) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports DIVIDE when an "
                    + "operand is a Double value, because OrientDB does not truncate integers");
        }
        if (arguments.stream().anyMatch(OrientNativeFunction::isDecimal)) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support DIVIDE with a "
                    + "BigDecimal, because OrientDB rounds the quotient to the scale of the dividend");
        }
        return "(" + operand(ScalarOperation.DIVIDE, 0, arguments) + " / "
                + operand(ScalarOperation.DIVIDE, 1, arguments) + ")";
    }

    private static boolean isDouble(FunctionArgument argument) {
        if (argument instanceof FunctionArgument.NativeArgument nested) {
            return ScalarOperation.find(nested.function().name())
                    .filter(operation -> operation != ScalarOperation.CONCAT && operation != ScalarOperation.LIKE)
                    .isPresent() && nested.function().arguments().stream().anyMatch(OrientNativeFunction::isDouble);
        }
        return value(argument) instanceof Double;
    }

    private static boolean isDecimal(FunctionArgument argument) {
        if (argument instanceof FunctionArgument.NativeArgument nested) {
            return nested.function().arguments().stream().anyMatch(OrientNativeFunction::isDecimal);
        }
        return value(argument) instanceof java.math.BigDecimal;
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

    private String operand(ScalarOperation operation, int index, List<FunctionArgument> arguments) {
        var argument = arguments.get(index);
        if (argument instanceof FunctionArgument.AttributePath path) {
            return attribute(path.path());
        }
        if (argument instanceof FunctionArgument.NativeArgument nested) {
            return function(nested.function());
        }
        if (argument instanceof FunctionArgument.NamedParameter parameter) {
            throw new IllegalStateException(
                    "Unbound parameter :" + parameter.name() + " in " + operation.name());
        }
        if (argument instanceof FunctionArgument.PositionalParameter parameter) {
            throw new IllegalStateException(
                    "Unbound parameter ?" + parameter.position() + " in " + operation.name());
        }
        return number(operation, index, value(argument));
    }

    private String number(ScalarOperation operation, int index, Object value) {
        if (value == null) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support a null operand in "
                    + operation.name());
        }
        if (!ArgumentType.NUMERIC.accepts(value)) {
            throw new IllegalArgumentException("Invalid argument type for " + operation.name() + " at position "
                    + (index + 1) + ": expected " + ArgumentType.NUMERIC + " but found " + value.getClass().getName());
        }
        if (value instanceof BigInteger big) {
            if (big.bitLength() > 63) {
                throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the integer "
                        + value + " because it does not fit in 64 bits");
            }
            return parameter(big.longValue());
        }
        return parameter(value);
    }

    // OrientDB matches the whole string with a Java regular expression and a non-string value never matches
    private String likeEscape(List<FunctionArgument> arguments) {
        var input = arguments.get(0);
        if (!(input instanceof FunctionArgument.AttributePath || input instanceof FunctionArgument.NativeArgument)
                || arguments.get(1) instanceof FunctionArgument.AttributePath
                || arguments.get(1) instanceof FunctionArgument.NativeArgument
                || arguments.get(2) instanceof FunctionArgument.AttributePath
                || arguments.get(2) instanceof FunctionArgument.NativeArgument) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE on an "
                    + "attribute with a pattern and an escape that are values");
        }
        if (!(value(arguments.get(1)) instanceof String pattern) || !(value(arguments.get(2)) instanceof String escape)) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support LIKE ESCAPE with a "
                    + "null pattern or escape");
        }
        var expression = argument(ScalarOperation.LIKE, input);
        return expression + " matches " + parameter(regex(pattern, escape));
    }

    private static String regex(String pattern, String escape) {
        LikeEscape.requireEscape(escape);
        var out = new StringBuilder("(?s)");
        for (var token : LikeEscape.tokenize(pattern, escape)) {
            out.append(switch (token.kind()) {
                case ONE -> ".";
                case MANY -> ".*";
                case LITERAL -> "\\x{" + Integer.toHexString(token.codePoint()) + "}";
            });
        }
        return out.toString();
    }

    private String argument(FunctionSignature function, FunctionArgument argument) {
        if (argument instanceof FunctionArgument.AttributePath path) {
            return attribute(path.path());
        }
        if (argument instanceof FunctionArgument.NativeArgument nested) {
            return function(nested.function());
        }
        throw new UnsupportedOperationException("The " + DATABASE + " driver supports only an "
                + "attribute or a native function as the argument of " + function.name());
    }

    private static String attribute(String name) {
        if (ID_FIELD.equals(name) || RID_FIELD.equals(name)) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the "
                    + name + " attribute in a native function predicate");
        }
        return QueryOSQLConverter.identifier(name);
    }

    private String parameter(Object value) {
        params.add(value);
        return "?";
    }
}
