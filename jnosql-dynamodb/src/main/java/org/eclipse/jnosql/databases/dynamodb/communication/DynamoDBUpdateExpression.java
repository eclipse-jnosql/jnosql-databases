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
package org.eclipse.jnosql.databases.dynamodb.communication;

import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.TypeReference;
import org.eclipse.jnosql.communication.Value;
import org.eclipse.jnosql.communication.ValueUtil;
import org.eclipse.jnosql.communication.driver.ReferenceTokens;
import org.eclipse.jnosql.communication.function.FunctionArgument;
import org.eclipse.jnosql.communication.function.NativeFunction;
import org.eclipse.jnosql.communication.function.ScalarOperation;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.Element;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.eclipse.jnosql.databases.dynamodb.communication.DynamoDBConverter.toAttributeValue;

/**
 * Translates the assignments of an update with a calculated value into a DynamoDB {@code SET} update expression.
 * <p>
 * DynamoDB evaluates the expression atomically on the stored item, so an assignment such as {@code stock = stock - 1}
 * is a single {@code UpdateItem} request with {@code SET #u0 = #u0 - :u1}. Only {@code ADD} and {@code SUBTRACT} with
 * an attribute or a number on each side, and the copy of another attribute, have an expression equivalent.
 * Multiplication, division, negation, concatenation, functions and nested calculations are rejected.
 * Attribute names and values are always placeholders, never text of the expression.
 *
 * @param expression the {@code SET} expression
 * @param names      the attribute name placeholders
 * @param values     the attribute value placeholders
 */
record DynamoDBUpdateExpression(String expression, Map<String, String> names, Map<String, AttributeValue> values) {

    static boolean isCalculated(List<Element> sets) {
        return sets.stream().anyMatch(element -> ReferenceTokens.calculated(element.value()).isPresent()
                || ReferenceTokens.contains(element.value()));
    }

    /**
     * Builds the expression and validates every assignment.
     *
     * @param sets the assignments
     * @param keys the attributes of the primary key, which cannot be assigned
     * @return the expression
     * @throws UnsupportedOperationException when an assignment has no DynamoDB equivalent
     */
    static DynamoDBUpdateExpression of(List<Element> sets, Set<String> keys) {
        if (sets.isEmpty()) {
            throw new IllegalArgumentException("DynamoDB update requires at least one assignment");
        }
        Set<String> targets = new HashSet<>();
        for (Element element : sets) {
            if (!targets.add(element.name())) {
                throw new UnsupportedOperationException("DynamoDB update does not support assigning the attribute "
                        + element.name() + " more than once");
            }
            if (keys.contains(element.name())) {
                throw new UnsupportedOperationException("DynamoDB cannot update the key attribute " + element.name());
            }
        }
        var builder = new Builder(targets);
        List<String> assignments = new ArrayList<>();
        for (Element element : sets) {
            assignments.add(builder.assignment(element));
        }
        return new DynamoDBUpdateExpression("SET " + String.join(", ", assignments), builder.names, builder.values);
    }

    /**
     * Reads the primary key from an update restriction.
     *
     * @param where the restriction
     * @return the key attributes and values, in declaration order
     * @throws UnsupportedOperationException when the restriction is not an equality on attributes
     */
    static Map<String, AttributeValue> key(CriteriaCondition where) {
        Map<String, AttributeValue> key = new LinkedHashMap<>();
        collect(where, key);
        return key;
    }

    private static void collect(CriteriaCondition condition, Map<String, AttributeValue> key) {
        if (condition.isNative() || condition.condition() != Condition.EQUALS && condition.condition() != Condition.AND) {
            throw new UnsupportedOperationException("A DynamoDB calculated update supports only equality on the "
                    + "primary key, because the update is a single UpdateItem request");
        }
        if (condition.condition() == Condition.AND) {
            condition.element().get(new TypeReference<List<CriteriaCondition>>() {
            }).forEach(each -> collect(each, key));
            return;
        }
        var element = condition.element();
        if (ReferenceTokens.contains(element.value())) {
            throw new UnsupportedOperationException("A DynamoDB calculated update does not support an attribute "
                    + "reference in the restriction");
        }
        var value = ValueUtil.convert(element.value());
        if (value == null || key.put(element.name(), toAttributeValue(value)) != null) {
            throw new UnsupportedOperationException("A DynamoDB calculated update requires one non-null equality "
                    + "per primary key attribute");
        }
    }

    private static final class Builder {

        private final Set<String> targets;
        private final Map<String, String> names = new HashMap<>();
        private final Map<String, AttributeValue> values = new HashMap<>();
        private final Map<String, String> placeholders = new HashMap<>();

        private Builder(Set<String> targets) {
            this.targets = targets;
        }

        private String assignment(Element element) {
            var target = name(element.name());
            var calculated = ReferenceTokens.calculated(element.value());
            if (calculated.isEmpty()) {
                if (ReferenceTokens.contains(element.value())) {
                    throw new UnsupportedOperationException("DynamoDB update does not support an attribute reference "
                            + "inside a collection");
                }
                var storable = DynamoDBConverter.storable(element);
                if (ReferenceTokens.contains(Value.of(storable))) {
                    throw new UnsupportedOperationException("DynamoDB update does not support an attribute reference "
                            + "inside a collection");
                }
                return target + " = " + value(storable);
            }
            if (calculated.get() instanceof ReferenceToken reference) {
                return target + " = " + read(reference.value(), element.name());
            }
            if (calculated.get() instanceof NativeFunction function) {
                return target + " = " + arithmetic(function, element.name());
            }
            throw new UnsupportedOperationException("DynamoDB update does not support the assignment "
                        + "of " + calculated.get().getClass().getName());
        }

        private String arithmetic(NativeFunction function, String target) {
            var signature = function.signature().orElseThrow(() -> new UnsupportedOperationException(
                    "DynamoDB update does not support the native function " + function.name()));
            if (signature != ScalarOperation.ADD && signature != ScalarOperation.SUBTRACT) {
                throw new UnsupportedOperationException("DynamoDB update expressions support only addition and "
                        + "subtraction, not " + function.name());
            }
            var operator = signature == ScalarOperation.ADD ? " + " : " - ";
            var arguments = function.arguments();
            return operand(arguments.get(0), target) + operator + operand(arguments.get(1), target);
        }

        private String operand(FunctionArgument argument, String target) {
            if (argument instanceof FunctionArgument.AttributePath path) {
                return read(path.path(), target);
            }
            if (argument instanceof FunctionArgument.Literal literal) {
                return number(literal.value());
            }
            if (argument instanceof FunctionArgument.ValueArgument value) {
                return number(value.value().get());
            }
            if (argument instanceof FunctionArgument.EvaluableArgument evaluable) {
                return number(evaluable.function().get());
            }
            if (argument instanceof FunctionArgument.NativeArgument nested) {
                throw new UnsupportedOperationException(
                        "DynamoDB update expressions do not support a nested calculation: " + nested.function().name());
            }
            throw new IllegalStateException("Unbound parameter in " + argument);
        }

        // the attributes of the item are read before the update, so an attribute written by another assignment is
        // rejected instead of relying on an evaluation order
        private String read(String attribute, String target) {
            if (attribute.contains(".")) {
                throw new UnsupportedOperationException("DynamoDB calculated update does not support the nested "
                        + "path " + attribute);
            }
            if (!attribute.equals(target) && targets.contains(attribute)) {
                throw new UnsupportedOperationException("DynamoDB update does not support reading the attribute "
                        + attribute + " that another assignment writes");
            }
            return name(attribute);
        }

        private String number(Object value) {
            if (!(value instanceof Number number) || number instanceof Double real && !Double.isFinite(real)
                    || number instanceof Float floating && !Float.isFinite(floating)) {
                throw new UnsupportedOperationException("DynamoDB update expressions support only finite numbers "
                        + "as values of an arithmetic operand but found " + value);
            }
            return value(number);
        }

        private String name(String attribute) {
            return placeholders.computeIfAbsent(attribute, key -> {
                var placeholder = "#u" + placeholders.size();
                names.put(placeholder, key);
                return placeholder;
            });
        }

        private String value(Object value) {
            var placeholder = ":u" + values.size();
            values.put(placeholder, toAttributeValue(value));
            return placeholder;
        }
    }
}
