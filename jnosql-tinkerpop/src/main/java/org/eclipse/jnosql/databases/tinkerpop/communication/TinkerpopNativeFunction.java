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
package org.eclipse.jnosql.databases.tinkerpop.communication;

import org.apache.tinkerpop.gremlin.process.traversal.GType;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.TextP;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.ValueUtil;
import org.eclipse.jnosql.communication.driver.LikeEscape;
import org.eclipse.jnosql.communication.driver.ReferenceTokens;
import org.eclipse.jnosql.communication.function.ArgumentType;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.eclipse.jnosql.communication.function.ScalarOperation;
import org.eclipse.jnosql.communication.function.StandardFunction;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.CriteriaOperand;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Translates the predicates that have a {@link CriteriaOperand.Function} operand or an attribute reference.
 * <p>
 * Only portable Gremlin steps are used, no lambda, script or client-side filtering:
 * <ul>
 *     <li>an attribute-to-attribute comparison ({@link ReferenceToken}) uses {@code as()}, {@code select()} and
 *     {@code where(P)}, whose comparison follows {@code P.eq}, {@code P.gt}, {@code P.gte}, {@code P.lt} and
 *     {@code P.lte};</li>
 *     <li>{@code CONCAT} uses the {@code concat()} step, and every stored operand is guarded with
 *     {@code P.typeOf(GType.STRING)} because the step throws a {@link ClassCastException} for other types;</li>
 *     <li>{@code LIKE ... ESCAPE} uses an anchored regular expression with {@link TextP#regex(String)}, whose
 *     match is a find and not a full match, and the same string guard;</li>
 *     <li>{@code BETWEEN} is inclusive of the upper bound ({@code P.between} is not).</li>
 * </ul>
 * Not supported because no Gremlin step has the contract semantics:
 * <ul>
 *     <li>{@code LOWER} and {@code UPPER} map to the {@code toLower()} and {@code toUpper()} steps, which use the
 *     default locale of the JVM instead of {@code Locale.ROOT}, so the result changes with the host locale
 *     (for example, a Turkish locale maps {@code "i"} to {@code "İ"});</li>
 *     <li>{@code LENGTH}, {@code LEFT} and {@code RIGHT} map only to the {@code length()} and
 *     {@code substring()} steps, which count UTF-16 units instead of code points;</li>
 *     <li>{@code ABS}, {@code ADD}, {@code SUBTRACT}, {@code MULTIPLY}, {@code DIVIDE}, {@code NEGATE} and
 *     {@code POSITIVE} have only the {@code math()} step, which converts every number to a double and loses
 *     precision.</li>
 * </ul>
 */
final class TinkerpopNativeFunction {

    private static final String DATABASE = "TinkerPop";
    private static final String VERTEX = "jnosql.vertex";
    private static final String RIGHT = "jnosql.right";
    private static final String LABEL = "jnosql.operand.";

    private int labels;

    private TinkerpopNativeFunction() {
    }

    private sealed interface Operand {
        record Attribute(String name) implements Operand {
        }

        record Constant(Object value) implements Operand {
        }

        record Concat(Operand left, Operand right) implements Operand {
        }
    }

    /**
     * Converts a native or reference predicate.
     *
     * @param condition the native condition
     * @return the filter traversal
     * @throws UnsupportedOperationException before the graph is touched, when the predicate cannot be translated
     */
    @SuppressWarnings("unchecked")
    static GraphTraversal<Vertex, Vertex> convert(CriteriaCondition condition) {
        return (GraphTraversal<Vertex, Vertex>) (GraphTraversal<?, ?>) new TinkerpopNativeFunction().predicate(condition);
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
            default -> !condition.isNative() && condition.element().value() != null
                    && ReferenceTokens.contains(condition.element().value());
        };
    }

    private GraphTraversal<Object, Object> predicate(CriteriaCondition condition) {
        var type = condition.condition();
        var left = condition.leftOperand();
        var right = condition.rightOperand();
        if (left instanceof CriteriaOperand.Function function && isLike(function.function())) {
            return likeEscape(function.function(), type, right);
        }
        if (left instanceof CriteriaOperand.Constant) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support a constant as the "
                    + "left operand of a native predicate");
        }
        var leftOperand = operand(left);
        if (right instanceof CriteriaOperand.Constant constant && !ReferenceTokens.contains(constant.value())) {
            return constantPredicate(type, leftOperand, constant);
        }
        var rightOperand = operand(right);
        var traversal = append(__.as(VERTEX), rightOperand, false).as(RIGHT).select(VERTEX);
        return append(traversal, leftOperand, false).where(comparison(type));
    }

    private static P<String> comparison(Condition type) {
        return switch (type) {
            case EQUALS -> P.eq(RIGHT);
            case GREATER_THAN -> P.gt(RIGHT);
            case GREATER_EQUALS_THAN -> P.gte(RIGHT);
            case LESSER_THAN -> P.lt(RIGHT);
            case LESSER_EQUALS_THAN -> P.lte(RIGHT);
            default -> throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the "
                    + type + " condition with a native function or an attribute reference as the right operand");
        };
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private GraphTraversal<Object, Object> constantPredicate(Condition type, Operand left,
                                                              CriteriaOperand.Constant constant) {
        P predicate = switch (type) {
            case EQUALS -> P.eq(required(constant, type));
            case GREATER_THAN -> P.gt(required(constant, type));
            case GREATER_EQUALS_THAN -> P.gte(required(constant, type));
            case LESSER_THAN -> P.lt(required(constant, type));
            case LESSER_EQUALS_THAN -> P.lte(required(constant, type));
            case IN -> P.within(ValueUtil.convertToList(constant.value()));
            case BETWEEN -> between(ValueUtil.convertToList(constant.value()));
            default -> throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the "
                    + type + " condition with a native function or an attribute reference");
        };
        return append(__.as(VERTEX), left, false).is(predicate);
    }

    private static Object required(CriteriaOperand.Constant constant, Condition type) {
        var value = ValueUtil.convert(constant.value());
        if (value == null) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support a null constant "
                    + "in " + type + " with a native function or an attribute reference");
        }
        return value;
    }

    // P.between excludes the upper bound
    private static P<Object> between(List<Object> values) {
        if (values.size() != 2) {
            throw new IllegalStateException("The between condition requires two parameters");
        }
        return P.gte(values.get(0)).and(P.lte(values.get(1)));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private GraphTraversal<Object, Object> likeEscape(NativeFunction function, Condition type,
                                                       CriteriaOperand right) {
        if (type != Condition.EQUALS || !(right instanceof CriteriaOperand.Constant constant)
                || !Boolean.TRUE.equals(constant.value().get())) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE as a "
                    + "predicate that must be true");
        }
        var arguments = function.arguments();
        if (!(arguments.get(0) instanceof FunctionArgument.AttributePath)
                && !(arguments.get(0) instanceof FunctionArgument.NativeArgument)) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver only supports LIKE ESCAPE on an "
                    + "attribute or a native function");
        }
        var pattern = value(arguments.get(1));
        var escape = value(arguments.get(2));
        if (pattern == null || escape == null) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support a null pattern "
                    + "or escape in LIKE ESCAPE");
        }
        if (!(pattern instanceof String text) || !(escape instanceof String escapeText)) {
            throw new IllegalArgumentException("Invalid argument type for LIKE: the pattern and the escape must be "
                    + "strings");
        }
        var input = argument(arguments.get(0), ScalarOperation.LIKE.name(), 0, ArgumentType.STRING);
        return append(__.as(VERTEX), input, true).is((P) TextP.regex(likeRegex(text, escapeText)));
    }

    // TextP.regex finds a match instead of matching the whole value, so the expression is anchored
    private static String likeRegex(String pattern, String escape) {
        LikeEscape.requireEscape(escape);
        var regex = new StringBuilder("(?s)\\A");
        for (var token : LikeEscape.tokenize(pattern, escape)) {
            regex.append(switch (token.kind()) {
                case ONE -> ".";
                case MANY -> ".*";
                case LITERAL -> Pattern.quote(new String(Character.toChars(token.codePoint())));
            });
        }
        return regex.append("\\z").toString();
    }

    private static boolean isLike(NativeFunction function) {
        return function.signature().filter(ScalarOperation.LIKE::equals).isPresent();
    }

    private Operand operand(CriteriaOperand operand) {
        return switch (operand) {
            case CriteriaOperand.Attribute attribute -> new Operand.Attribute(attribute.name());
            case CriteriaOperand.Function function -> function(function.function());
            case CriteriaOperand.Constant constant -> {
                var calculated = ReferenceTokens.calculated(constant.value());
                if (calculated.isPresent() && calculated.get() instanceof ReferenceToken reference) {
                    yield new Operand.Attribute(reference.value());
                }
                if (ReferenceTokens.contains(constant.value())) {
                    throw new UnsupportedOperationException("The " + DATABASE + " driver does not support an "
                            + "attribute reference inside a collection");
                }
                yield new Operand.Constant(ValueUtil.convert(constant.value()));
            }
        };
    }

    private Operand function(NativeFunction function) {
        var signature = function.signature().orElseThrow(() -> new UnsupportedOperationException(
                "The " + DATABASE + " driver does not support the native function " + function.name()));
        if (signature instanceof StandardFunction) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the native "
                    + "function " + function.name() + ": the Gremlin steps do not follow the JNoSQL function "
                    + "contract (default-locale case mapping, UTF-16 length and substring, double-based math)");
        }
        if (signature != ScalarOperation.CONCAT) {
            throw new UnsupportedOperationException("The " + DATABASE + " driver does not support the scalar "
                    + "operation " + function.name() + ": the only Gremlin arithmetic is the math() step, which "
                    + "converts every number to a double and loses precision");
        }
        var arguments = function.arguments();
        var types = signature.parameters();
        return new Operand.Concat(argument(arguments.get(0), function.name(), 0, types.get(0)),
                argument(arguments.get(1), function.name(), 1, types.get(1)));
    }

    private Operand argument(FunctionArgument argument, String function, int index, ArgumentType type) {
        return switch (argument) {
            case FunctionArgument.AttributePath path -> new Operand.Attribute(path.path());
            case FunctionArgument.NativeArgument nested -> function(nested.function());
            case FunctionArgument.NamedParameter parameter -> throw new IllegalStateException(
                    "Unbound parameter :" + parameter.name() + " in " + function);
            case FunctionArgument.PositionalParameter parameter -> throw new IllegalStateException(
                    "Unbound parameter ?" + parameter.position() + " in " + function);
            default -> {
                var value = value(argument);
                if (value == null) {
                    throw new UnsupportedOperationException("The " + DATABASE + " driver does not support a null "
                            + "argument in native " + function);
                }
                if (!type.accepts(value)) {
                    throw new IllegalArgumentException("Invalid argument type for " + function + " at position "
                            + (index + 1) + ": expected " + type + " but found " + value.getClass().getName());
                }
                yield new Operand.Constant(value);
            }
        };
    }

    private static Object value(FunctionArgument argument) {
        return switch (argument) {
            case FunctionArgument.Literal literal -> literal.value();
            case FunctionArgument.ValueArgument value -> value.value().get();
            case FunctionArgument.EvaluableArgument nested -> nested.function().get();
            default -> throw new UnsupportedOperationException("The " + DATABASE + " driver only supports a value "
                    + "as the pattern and the escape of LIKE ESCAPE");
        };
    }

    // the current traverser is the vertex before the call and the value of the operand after it
    private GraphTraversal<Object, Object> append(GraphTraversal<Object, Object> traversal, Operand operand,
                                                  boolean string) {
        return switch (operand) {
            case Operand.Attribute attribute -> {
                var values = cast(traversal.values(attribute.name()));
                yield string ? values.is(P.typeOf(GType.STRING)) : values;
            }
            case Operand.Constant constant -> cast(traversal.constant(constant.value()));
            case Operand.Concat concat -> concat(traversal, concat);
        };
    }

    @SuppressWarnings("unchecked")
    private GraphTraversal<Object, Object> concat(GraphTraversal<Object, Object> traversal, Operand.Concat concat) {
        if (concat.right() instanceof Operand.Constant constant) {
            return cast(append(traversal, concat.left(), true).concat((String) constant.value()));
        }
        var label = LABEL + labels++;
        var prepared = append(traversal, concat.right(), true).as(label).select(VERTEX);
        return cast(append(prepared, concat.left(), true).concat(__.<Object, String>select(label)));
    }

    @SuppressWarnings("unchecked")
    private static GraphTraversal<Object, Object> cast(GraphTraversal<?, ?> traversal) {
        return (GraphTraversal<Object, Object>) traversal;
    }
}
