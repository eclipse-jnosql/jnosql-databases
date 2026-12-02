/*
 *  Copyright (c) 2022 Contributors to the Eclipse Foundation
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
import org.bson.conversions.Bson;
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.TypeReference;
import org.eclipse.jnosql.communication.ValueUtil;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.Element;

import java.util.List;
import java.util.regex.Pattern;

final class DocumentQueryConversor {

    private DocumentQueryConversor() {
    }

    public static Bson convert(CriteriaCondition condition) {
        if (condition.isNative() || NativeFunctionFilter.isReference(condition)) {
            return NativeFunctionFilter.convert(condition);
        }
        Element document = condition.element();
        String field = field(document.name());
        Object value = ValueUtil.convert(document.value(), MongoDBValueWriteDecorator.MONGO_DB_VALUE_WRITER);
        return switch (condition.condition()) {
            case EQUALS -> Filters.eq(field, value);
            case GREATER_THAN -> Filters.gt(field, value);
            case GREATER_EQUALS_THAN -> Filters.gte(field, value);
            case LESSER_THAN -> Filters.lt(field, value);
            case LESSER_EQUALS_THAN -> Filters.lte(field, value);
            case IN -> {
                List<Object> inList = ValueUtil.convertToList(document.value(), MongoDBValueWriteDecorator.MONGO_DB_VALUE_WRITER);
                yield Filters.in(field, inList.toArray());
            }
            case NOT -> {
                var criteriaCondition = document.get(CriteriaCondition.class);
                if (!criteriaCondition.isNative() && Condition.EQUALS.equals(criteriaCondition.condition())) {
                    Element element = criteriaCondition.element();
                    if (element.get() == null) {
                        yield Filters.exists(element.name(), true);
                    }
                }
                yield Filters.nor(convert(criteriaCondition));
            }
            case LIKE -> Filters.regex(field, Pattern.compile(prepareRegexValue(value.toString())));
            case CONTAINS -> Filters.regex(field, Pattern.compile(prepareContains(value.toString())));
            case STARTS_WITH -> Filters.regex(field, Pattern.compile(prepareStartsWith(value.toString())));
            case ENDS_WITH -> Filters.regex(field, Pattern.compile(prepareEndsWith(value.toString())));
            case AND -> {
                List<CriteriaCondition> andConditions = condition.element().value().get(new TypeReference<>() {
                });
                yield Filters.and(andConditions.stream()
                        .map(DocumentQueryConversor::convert).toList());
            }
            case OR -> {
                List<CriteriaCondition> orConditions = condition.element().value().get(new TypeReference<>() {
                });
                yield Filters.or(orConditions.stream()
                        .map(DocumentQueryConversor::convert).toList());
            }
            case BETWEEN -> {
                List<Object> betweenList = ValueUtil.convertToList(document.value(), MongoDBValueWriteDecorator.MONGO_DB_VALUE_WRITER);
                yield Filters.and(Filters.gte(field, betweenList.get(0)),
                        Filters.lte(field, betweenList.get(1)));

            }
            default -> throw new UnsupportedOperationException("The condition " + condition.condition()
                    + " is not supported from mongoDB Driver");
        };
    }

    static String prepareRegexValue(String likePattern) {
        if (likePattern == null) {
            return "(?!)"; // never matches
        }
        StringBuilder sb = new StringBuilder("^");
        for (char c : likePattern.toCharArray()) {
            switch (c) {
                case '%':
                    sb.append(".*");
                    break;
                case '_':
                    sb.append('.');
                    break;
                default:
                    sb.append(Pattern.quote(String.valueOf(c)));
            }
        }
        sb.append('$');
        return sb.toString();
    }

    static String prepareStartsWith(String raw) {
        if (raw == null) return "(?!)";
        return "^" + Pattern.quote(raw) + ".*$";
    }
    static String prepareEndsWith(String raw) {
        if (raw == null) return "(?!)";
        return "^.*" + Pattern.quote(raw) + "$";
    }

    static String prepareContains(String raw) {
        if (raw == null) return "(?!)";
        return "^.*" + Pattern.quote(raw) + ".*$";
    }

    static String field(String name) {
        String[] parts = name.split("\\.", -1);
        for (String part : parts) {
            if (part.isEmpty()) {
                throw new IllegalArgumentException("Invalid MongoDB field name: " + name);
            }
        }
        if (parts[0].charAt(0) == '$') {
            throw new IllegalArgumentException("Invalid MongoDB field name: " + name);
        }
        return name;
    }

}
