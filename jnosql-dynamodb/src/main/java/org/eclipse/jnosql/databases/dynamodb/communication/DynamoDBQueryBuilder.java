/*
 * Copyright (c) 2024 Contributors to the Eclipse Foundation
 * All rights reserved. This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License 2.0
 * and Apache License v2.0 which accompanies this distribution.
 * The Eclipse Public License is available at https://www.eclipse.org/legal/epl-2.0
 * and the Apache License v2.0 is available at https://www.apache.org/licenses/LICENSE-2.0.
 *
 * You may elect to redistribute this code under either of these licenses.
 *
 * Contributors:
 *
 * Maximillian Arruda
 */

package org.eclipse.jnosql.databases.dynamodb.communication;

import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.ReferenceToken;
import org.eclipse.jnosql.communication.TypeReference;
import org.eclipse.jnosql.communication.driver.ReferenceTokens;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.Element;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.eclipse.jnosql.databases.dynamodb.communication.DynamoDBConverter.toAttributeValue;

abstract class DynamoDBQueryBuilder implements Supplier<DynamoDBQuery> {

    protected void condition(CriteriaCondition condition,
                             StringBuilder filterExpression,
                             Map<String, String> expressionAttributeNames,
                             Map<String, AttributeValue> expressionAttributeValues) {
        requireNoNativeFunction(condition);
        var element = condition.element();

        switch (condition.condition()) {
            case EQUALS:
                predicate(" = ", element, filterExpression, expressionAttributeNames, expressionAttributeValues);
                break;
            case LIKE:
                predicateLike(element, filterExpression, expressionAttributeNames, expressionAttributeValues);
                break;
            case IN:
                predicateIn(element, filterExpression, expressionAttributeNames, expressionAttributeValues);
                break;
            case GREATER_THAN:
                predicate(" > ", element, filterExpression, expressionAttributeNames, expressionAttributeValues);
                break;
            case LESSER_THAN:
                predicate(" < ", element, filterExpression, expressionAttributeNames, expressionAttributeValues);
                break;
            case GREATER_EQUALS_THAN:
                predicate(" >= ", element, filterExpression, expressionAttributeNames, expressionAttributeValues);
                break;
            case LESSER_EQUALS_THAN:
                predicate(" <= ", element, filterExpression, expressionAttributeNames, expressionAttributeValues);
                break;
            case BETWEEN:
                predicateBetween(element, filterExpression, expressionAttributeNames, expressionAttributeValues);
                break;
            case AND:
                appendCondition(element.get(new TypeReference<>() {
                }), " AND ", filterExpression, expressionAttributeNames, expressionAttributeValues);
                break;
            case OR:
                appendCondition(element.get(new TypeReference<>() {
                }), " OR ", filterExpression, expressionAttributeNames, expressionAttributeValues);
                break;
            case NOT:
                filterExpression.append(" NOT (");
                condition(element.get(CriteriaCondition.class), filterExpression, expressionAttributeNames, expressionAttributeValues);
                filterExpression.append(')');
                break;
            default:
                throw new IllegalArgumentException("Unknown condition " + condition.condition());
        }
    }

    /**
     * DynamoDB expressions have no equivalent of ABS, LOWER, UPPER, LEFT or RIGHT, and {@code size()} counts bytes for
     * strings, which differs from the LENGTH contract, so every native function predicate is rejected.
     */
    static void requireNoNativeFunction(CriteriaCondition condition) {
        if (condition.isNative()) {
            throw new UnsupportedOperationException("Native functions in predicates are not supported in the DynamoDB driver");
        }
        Condition type = condition.condition();
        if (Condition.AND.equals(type) || Condition.OR.equals(type)) {
            condition.element().get(new TypeReference<List<CriteriaCondition>>() {
            }).forEach(DynamoDBQueryBuilder::requireNoNativeFunction);
        } else if (Condition.NOT.equals(type)) {
            requireNoNativeFunction(condition.element().get(CriteriaCondition.class));
        }
    }

    private void predicateIn(Element element,
                             StringBuilder filterExpression,
                             Map<String, String> expressionAttributeNames,
                             Map<String, AttributeValue> expressionAttributeValues) {
        requireNoReference(element);
        var name = element.name();

        var attributeName = nextAttributeName(expressionAttributeNames);
        expressionAttributeNames.put(attributeName, name);
        filterExpression.append(attributeName).append(" IN (");

        List<String> valuesExpressionNames = new LinkedList<>();
        ((Iterable<?>) element.get()).forEach(value -> {
            var attributeValueName = nextAttributeValue(expressionAttributeValues);
            valuesExpressionNames.add(attributeValueName);
            expressionAttributeValues.put(attributeValueName, toAttributeValue(value));
        });

        filterExpression.append(String.join(", ", valuesExpressionNames));
        filterExpression.append(") ");
    }

    private void appendCondition(List<CriteriaCondition> conditions,
                                 String condition,
                                 StringBuilder filterExpression,
                                 Map<String, String> expressionAttributeNames,
                                 Map<String, AttributeValue> expressionAttributeValues) {

        String separator = "";
        for (CriteriaCondition criteriaCondition : conditions) {
            filterExpression.append(separator);
            boolean grouped = criteriaCondition.condition() == Condition.AND
                    || criteriaCondition.condition() == Condition.OR;
            if (grouped) {
                filterExpression.append('(');
            }
            condition(criteriaCondition, filterExpression, expressionAttributeNames, expressionAttributeValues);
            if (grouped) {
                filterExpression.append(')');
            }
            separator = condition;
        }
    }

    private void predicateBetween(Element element,
                                  StringBuilder filterExpression,
                                  Map<String, String> expressionAttributeNames,
                                  Map<String, AttributeValue> expressionAttributeValues) {
        requireNoReference(element);

        var name = element.name();

        List<Object> values = new ArrayList<>();
        ((Iterable<?>) element.get()).forEach(values::add);

        var attributeName = nextAttributeName(expressionAttributeNames);
        expressionAttributeNames.put(attributeName, name);

        filterExpression.append(attributeName).append(" BETWEEN ");

        var fistAttributeValueName = nextAttributeValue(expressionAttributeValues);
        expressionAttributeValues.put(fistAttributeValueName, toAttributeValue(values.getFirst()));
        filterExpression.append(fistAttributeValueName).append(" AND ");

        var secondAttributeValueName = nextAttributeValue(expressionAttributeValues);
        expressionAttributeValues.put(secondAttributeValueName, toAttributeValue(values.get(1)));
        filterExpression.append(secondAttributeValueName);

    }

    private void predicateLike(Element element,
                               StringBuilder filterExpression,
                               Map<String, String> expressionAttributeNames,
                               Map<String, AttributeValue> expressionAttributeValues) {
        requireNoReference(element);

        var name = element.name();
        var value = toAttributeValue(element.get());

        var attributeName = nextAttributeName(expressionAttributeNames);
        var attributeValueName = nextAttributeValue(expressionAttributeValues);

        filterExpression.append("begins_with(")
                .append(attributeName).append(',')
                .append(attributeValueName).append(')');

        expressionAttributeNames.put(attributeName, name);
        expressionAttributeValues.put(attributeValueName, value);
    }

    protected void predicate(String operator,
                             Element element,
                             StringBuilder filterExpression,
                             Map<String, String> expressionAttributeNames,
                             Map<String, AttributeValue> expressionAttributeValues) {

        var name = element.name();
        var reference = ReferenceTokens.calculated(element.value());
        if (reference.isPresent()) {
            referenceComparison(operator, element, reference.get(), filterExpression, expressionAttributeNames);
            return;
        }
        requireNoReference(element);
        var value = toAttributeValue(element.get());

        var attributeName = nextAttributeName(expressionAttributeNames);
        var attributeValueName = nextAttributeValue(expressionAttributeValues);

        filterExpression.append(attributeName).append(operator).append(attributeValueName);
        expressionAttributeNames.put(attributeName, name);
        expressionAttributeValues.put(attributeValueName, value);

    }

    // DynamoDB expressions compare two attribute paths natively
    private void referenceComparison(String operator, Element element, Object reference,
                                     StringBuilder filterExpression, Map<String, String> expressionAttributeNames) {
        if (!(reference instanceof ReferenceToken token)) {
            throw new UnsupportedOperationException("DynamoDB predicates do not support a calculation as a value");
        }
        var left = nextAttributeName(expressionAttributeNames);
        expressionAttributeNames.put(left, element.name());
        var right = nextAttributeName(expressionAttributeNames);
        expressionAttributeNames.put(right, token.value());
        filterExpression.append(left).append(operator).append(right);
    }

    private static void requireNoReference(Element element) {
        if (ReferenceTokens.contains(element.value())) {
            throw new UnsupportedOperationException("DynamoDB supports an attribute reference only in a comparison "
                    + "with =, <, <=, > or >=");
        }
    }

    protected String nextAttributeName(Map<String, String> expressionAttributeNames) {
        return "#n" + expressionAttributeNames.size();
    }

    protected String nextAttributeValue(Map<String, AttributeValue> expressionAttributeValues) {
        return ":v" + expressionAttributeValues.size();
    }

}
