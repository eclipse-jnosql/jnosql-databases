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
package org.eclipse.jnosql.databases.mongodb.communication;

import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.Decimal128;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.List;

/**
 * Translates a predicate that has a {@link CriteriaOperand.Function} operand into a MongoDB {@code $expr} filter.
 * <p>
 * Every function becomes a structured aggregation expression. Constants are always wrapped in {@code $literal}, so a
 * value such as {@code "$name"} is never read as a field path, and attributes are validated before being turned into
 * a field path. The semantics follow the shared function contract:
 * <ul>
 *     <li>{@code LENGTH}, {@code LEFT} and {@code RIGHT} count Unicode code points ({@code $strLenCP},
 *     {@code $substrCP});</li>
 *     <li>a null or missing attribute makes the function result null (MongoDB would otherwise return an empty
 *     string or fail);</li>
 *     <li>a stored attribute used as a string argument must be a string, otherwise MongoDB fails the query instead of
 *     coercing the value;</li>
 *     <li>a null result never satisfies an ordering comparison, and two expressions are only equal when neither is
 *     null; comparing with a null constant tests for null.</li>
 * </ul>
 * Known limitation: {@code $toLower} and {@code $toUpper} only have a defined behavior for ASCII characters, so
 * {@code LOWER} and {@code UPPER} do not convert non-ASCII letters the way {@code String.toLowerCase(Locale.ROOT)}
 * does.
 * <p>
 * The scalar operations reuse the same expression tree:
 * <ul>
 *     <li>an attribute-to-attribute comparison ({@link ReferenceToken}) compares the two field paths;</li>
 *     <li>{@code ADD}, {@code SUBTRACT}, {@code MULTIPLY} and unary signs become {@code $add}, {@code $subtract},
 *     {@code $multiply} and {@code $multiply} by {@code -1}, and a stored operand must be a number;</li>
 *     <li>{@code DIVIDE} is only accepted when an operand is a {@code Double} or {@code BigDecimal} value, because
 *     {@code $divide} never truncates integers the way the Java contract does, and a constant zero divisor is
 *     rejected;</li>
 *     <li>{@code CONCAT} becomes {@code $concat} and a stored operand must be a string;</li>
 *     <li>{@code LIKE ... ESCAPE} becomes a {@code $regexMatch} whose pattern and escape must be values, because the
 *     regular expression is built by the driver. Integer arithmetic overflow is promoted by MongoDB instead of
 *     failing.</li>
 * </ul>
 */
final class NativeFunctionFilter {

    private static final String DATABASE = "MongoDB";

    private NativeFunctionFilter() {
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

    static Bson convert(CriteriaCondition condition) {
        var left = condition.leftOperand();
        var right = condition.rightOperand();
        Condition type = condition.condition();
        return Filters.expr(switch (type) {
            case EQUALS -> equality(left, right);
            case GREATER_THAN -> ordering("$gt", left, right);
            case GREATER_EQUALS_THAN -> ordering("$gte", left, right);
            case LESSER_THAN -> ordering("$lt", left, right);
            case LESSER_EQUALS_THAN -> ordering("$lte", left, right);
            case LIKE -> like(left, right);
            case IN -> in(left, right);
            case BETWEEN -> between(left, right);
            default -> throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the "
                    + type + " condition with a native function operand");
        });
    }

    private static Object equality(CriteriaOperand left, CriteriaOperand right) {
        if (isLikeEscape(left)) {
            return likeCondition((CriteriaOperand.Function) left, right);
        }
        var leftExpression = expression(left);
        if (right instanceof CriteriaOperand.Constant constant && constant.value().isNull()) {
            return new Document("$eq", List.of(leftExpression, literal(null)));
        }
        var rightExpression = expression(right);
        return notNull(new Document("$eq", List.of(leftExpression, rightExpression)), leftExpression, rightExpression);
    }

    private static boolean isLikeEscape(CriteriaOperand operand) {
        return operand instanceof CriteriaOperand.Function function
                && ScalarOperation.find(function.function().name()).filter(ScalarOperation.LIKE::equals).isPresent();
    }

    private static Object likeCondition(CriteriaOperand.Function left, CriteriaOperand right) {
        if (right instanceof CriteriaOperand.Constant constant && Boolean.TRUE.equals(constant.value().get())) {
            return function(left.function(), 0);
        }
        throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE as a "
                + "predicate that must be true");
    }

    private static Document ordering(String operator, CriteriaOperand left, CriteriaOperand right) {
        var leftExpression = expression(left);
        var rightExpression = expression(right);
        return notNull(new Document(operator, List.of(leftExpression, rightExpression)), leftExpression,
                rightExpression);
    }

    private static Document like(CriteriaOperand left, CriteriaOperand right) {
        requireString(left, "LIKE");
        var constant = constant(right, "LIKE");
        var pattern = constant.value().isNull() ? null : constant.value().get().toString();
        var regex = new Document("input", expression(left))
                .append("regex", DocumentQueryConversor.prepareRegexValue(pattern));
        return new Document("$regexMatch", regex);
    }

    private static Document in(CriteriaOperand left, CriteriaOperand right) {
        var constant = constant(right, "IN");
        List<Object> values = ValueUtil.convertToList(constant.value(),
                MongoDBValueWriteDecorator.MONGO_DB_VALUE_WRITER);
        return new Document("$in", List.of(expression(left), literal(values)));
    }

    private static Document between(CriteriaOperand left, CriteriaOperand right) {
        var constant = constant(right, "BETWEEN");
        List<Object> values = ValueUtil.convertToList(constant.value(),
                MongoDBValueWriteDecorator.MONGO_DB_VALUE_WRITER);
        var expression = expression(left);
        var lower = literal(values.get(0));
        var upper = literal(values.get(1));
        return new Document("$and", List.of(
                new Document("$ne", Arrays.asList(expression, null)),
                new Document("$gte", List.of(expression, lower)),
                new Document("$lte", List.of(expression, upper))));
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

    private static Document notNull(Document comparison, Object left, Object right) {
        return new Document("$and", List.of(
                new Document("$ne", Arrays.asList(left, null)),
                new Document("$ne", Arrays.asList(right, null)),
                comparison));
    }

    private static void requireString(CriteriaOperand operand, String predicate) {
        if (operand instanceof CriteriaOperand.Function function
                && function.function().signature().map(FunctionSignature::result)
                .filter(result -> result != ResultType.STRING).isPresent()) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support " + predicate
                    + " on the numeric result of native " + function.function().name());
        }
    }

    private static Object expression(CriteriaOperand operand) {
        return switch (operand) {
            case CriteriaOperand.Attribute attribute -> attribute(attribute.name());
            case CriteriaOperand.Constant constant -> constantExpression(constant);
            case CriteriaOperand.Function function -> function(function.function(), 0);
        };
    }

    private static Object constantExpression(CriteriaOperand.Constant constant) {
        var calculated = ReferenceTokens.calculated(constant.value());
        if (calculated.isPresent() && calculated.get() instanceof ReferenceToken reference) {
            return attribute(reference.value());
        }
        if (ReferenceTokens.contains(constant.value())) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support an attribute "
                    + "reference inside a collection");
        }
        return literal(ValueUtil.convert(constant.value(), MongoDBValueWriteDecorator.MONGO_DB_VALUE_WRITER));
    }

    /**
     * Translates the content of a calculated assignment into an aggregation expression.
     *
     * @param content a {@link NativeFunction} or a {@link ReferenceToken}
     * @return the aggregation expression
     * @throws UnsupportedOperationException when the content cannot be translated
     */
    static Object calculated(Object content) {
        return switch (content) {
            case ReferenceToken reference -> attribute(reference.value());
            case NativeFunction function -> function(function, 0);
            default -> throw new UnsupportedOperationException("The " + DATABASE
                    + " driver cannot translate the assignment " + content);
        };
    }

    private static Object function(NativeFunction function, int depth) {
        var signature = function.signature().orElseThrow(() -> new UnsupportedOperationException(
                "The " + DATABASE + " driver does not support the native function " + function.name()));
        if (signature == ScalarOperation.LIKE) {
            return likeEscape(function, depth);
        }
        if (signature instanceof ScalarOperation operation) {
            requireDivision(operation, function.arguments());
        }
        var arguments = function.arguments();
        var types = signature.parameters();
        var variables = new Document();
        var names = new ArrayList<String>();
        for (int index = 0; index < arguments.size(); index++) {
            var name = "f" + depth + "a" + index;
            names.add("$$" + name);
            variables.append(name, argument(signature, index, types.get(index), arguments.get(index), depth));
        }
        var nullCheck = names.stream().<Object>map(name -> new Document("$eq", Arrays.asList(name, null))).toList();
        var body = new Document("$cond", Arrays.asList(new Document("$or", nullCheck), null, apply(signature, names)));
        return new Document("$let", new Document("vars", variables).append("in", body));
    }

    private static Object apply(FunctionSignature function, List<String> arguments) {
        if (function instanceof ScalarOperation operation) {
            return applyScalar(operation, arguments);
        }
        var text = arguments.get(0);
        return switch ((StandardFunction) function) {
            case ABS -> new Document("$abs", text);
            case LENGTH -> new Document("$strLenCP", text);
            case LOWER -> new Document("$toLower", text);
            case UPPER -> new Document("$toUpper", text);
            case LEFT -> new Document("$substrCP", List.of(text, 0, arguments.get(1)));
            case RIGHT -> {
                var start = new Document("$max", List.of(0,
                        new Document("$subtract", List.of(new Document("$strLenCP", text), arguments.get(1)))));
                yield new Document("$substrCP", List.of(text, start, arguments.get(1)));
            }
        };
    }

    private static Object applyScalar(ScalarOperation operation, List<String> arguments) {
        return switch (operation) {
            case ADD -> new Document("$add", List.of(arguments.get(0), arguments.get(1)));
            case SUBTRACT -> new Document("$subtract", List.of(arguments.get(0), arguments.get(1)));
            case MULTIPLY -> new Document("$multiply", List.of(arguments.get(0), arguments.get(1)));
            case DIVIDE -> new Document("$divide", List.of(arguments.get(0), arguments.get(1)));
            case NEGATE -> new Document("$multiply", List.of(-1, arguments.get(0)));
            case POSITIVE -> arguments.get(0);
            case CONCAT -> new Document("$concat", List.of(arguments.get(0), arguments.get(1)));
            case LIKE -> throw new UnsupportedOperationException("LIKE is translated as a regular expression");
        };
    }

    // $divide always returns a double, while the shared contract truncates integer division
    private static void requireDivision(ScalarOperation operation, List<FunctionArgument> arguments) {
        if (operation != ScalarOperation.DIVIDE) {
            return;
        }
        if (isZero(value(arguments.get(1)))) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support a division by zero");
        }
        if (!isFractional(arguments.get(0)) && !isFractional(arguments.get(1))) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports DIVIDE when an "
                    + "operand is a Double or BigDecimal value, because $divide does not truncate integers");
        }
    }

    private static Object value(FunctionArgument argument) {
        return switch (argument) {
            case FunctionArgument.Literal literal -> literal.value();
            case FunctionArgument.ValueArgument value -> value.value().get();
            case FunctionArgument.EvaluableArgument nested -> nested.function().get();
            default -> null;
        };
    }

    private static boolean isZero(Object value) {
        return switch (value) {
            case BigDecimal decimal -> decimal.signum() == 0;
            case Number number -> number.doubleValue() == 0D;
            case null, default -> false;
        };
    }

    private static boolean isFractional(FunctionArgument argument) {
        if (argument instanceof FunctionArgument.NativeArgument nested) {
            return ScalarOperation.find(nested.function().name())
                    .filter(operation -> operation != ScalarOperation.CONCAT && operation != ScalarOperation.LIKE)
                    .isPresent() && nested.function().arguments().stream().anyMatch(NativeFunctionFilter::isFractional);
        }
        var value = value(argument);
        return value instanceof Double || value instanceof BigDecimal;
    }

    private static Object likeEscape(NativeFunction function, int depth) {
        var arguments = function.arguments();
        var pattern = value(arguments.get(1));
        var escape = value(arguments.get(2));
        if (isNotConstant(arguments.get(1)) || isNotConstant(arguments.get(2))) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE with a "
                    + "pattern and an escape that are values");
        }
        var input = argument(ScalarOperation.LIKE, 0, ArgumentType.STRING, arguments.get(0), depth);
        if (pattern == null || escape == null) {
            return literal(null);
        }
        if (!(pattern instanceof String text) || !(escape instanceof String escapeText)) {
            throw new IllegalArgumentException("Invalid argument type for LIKE: the pattern and the escape must be strings");
        }
        var regex = new StringBuilder("^");
        LikeEscape.requireEscape(escapeText);
        for (var token : LikeEscape.tokenize(text, escapeText)) {
            regex.append(switch (token.kind()) {
                case ONE -> ".";
                case MANY -> ".*";
                case LITERAL -> "\\x{" + Integer.toHexString(token.codePoint()) + "}";
            });
        }
        regex.append("\\z");
        return new Document("$regexMatch", new Document("input", input).append("regex", regex.toString())
                .append("options", "s"));
    }

    private static boolean isNotConstant(FunctionArgument argument) {
        return argument instanceof FunctionArgument.AttributePath || argument instanceof FunctionArgument.NativeArgument;
    }

    private static Object argument(FunctionSignature function, int index, ArgumentType type,
                                   FunctionArgument argument, int depth) {
        return switch (argument) {
            case FunctionArgument.AttributePath path -> {
                if (type == ArgumentType.INTEGER) {
                    throw unsupportedLength(function);
                }
                yield switch (type) {
                    case STRING -> stringAttribute(path.path());
                    case NUMERIC -> function instanceof ScalarOperation ? numericAttribute(path.path())
                            : attribute(path.path());
                    default -> attribute(path.path());
                };
            }
            return type == ArgumentType.STRING ? stringAttribute(path.path()) : attribute(path.path());
        }
        if (argument instanceof FunctionArgument.NativeArgument nested) {
            if (type == ArgumentType.INTEGER && !"LENGTH".equals(nested.function().name().toUpperCase(
                    Locale.ROOT))) {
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

    private static Object constant(FunctionSignature function, int index, ArgumentType type, Object value) {
        if (value != null && !type.accepts(value)) {
            throw new IllegalArgumentException("Invalid argument type for " + function.name() + " at position "
                    + (index + 1) + ": expected " + type + " but found " + value.getClass().getName());
        }
        if (type == ArgumentType.INTEGER && value != null) {
            return literal(length(function, value));
        }
        if (type == ArgumentType.NUMERIC && function instanceof ScalarOperation && value != null) {
            return literal(numeric(value));
        }
        return literal(value);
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
        if (value instanceof BigDecimal decimal) {
            try {
                return new Decimal128(decimal);
            } catch (NumberFormatException exception) {
                throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the decimal "
                        + value + " because it is out of the Decimal128 range", exception);
            }
        }
        return value;
    }

    // $isNumber lets numbers through, and the failing $abs makes the query fail instead of coercing a date or text
    private static Object numericAttribute(String name) {
        var attribute = attribute(name);
        return new Document("$cond", List.of(new Document("$isNumber", attribute), attribute,
                new Document("$abs", attribute)));
    }

    private static Object attribute(String name) {
        var path = DocumentQueryConversor.field(name);
        for (String part : path.split("\\.")) {
            if (part.charAt(0) == '$') {
                throw new IllegalArgumentException("Invalid MongoDB field name: " + name);
            }
        }
        return new Document("$ifNull", Arrays.asList("$" + path, null));
    }

    // $strLenCP only accepts strings: it makes the query fail instead of coercing a number or a date
    private static Object stringAttribute(String name) {
        var attribute = attribute(name);
        var isString = new Document("$eq", List.of(new Document("$type", attribute), "string"));
        return new Document("$cond", Arrays.asList(new Document("$eq", Arrays.asList(attribute, null)), null,
                new Document("$cond", List.of(isString, attribute, new Document("$strLenCP", attribute)))));
    }

    private static Document literal(Object value) {
        return new Document("$literal", value);
    }
}
