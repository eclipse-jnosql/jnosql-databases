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
 *   Maximillian Arruda
 */
package org.eclipse.jnosql.databases.couchbase.communication;

import com.couchbase.client.java.json.JsonObject;
import jakarta.data.Direction;
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.TypeReference;
import org.eclipse.jnosql.communication.driver.StringMatch;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.Element;
import org.eclipse.jnosql.communication.semistructured.SelectQuery;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

record N1QLSelectQueryBuilder(SelectQuery query, String database, String scope,
                              boolean shouldCount) implements N1QLBuilder {
    @Override
    public N1QLQuery get() {

        StringBuilder n1ql = new StringBuilder();
        JsonObject params = JsonObject.create();
        List<String> ids = new ArrayList<>();

        n1ql.append("select ");
        n1ql.append(select()).append(' ');
        n1ql.append("from ")
                .append(quoteIdentifier(database)).append(".")
                .append(quoteIdentifier(scope)).append(".")
                .append(quoteIdentifier(query.name()));

        query.condition().ifPresent(c -> {
            if (!shouldCount && !c.isNative() && !N1QLNativeFunction.isReference(c) && isIdLookup(c)) {
                List<String> lookupIds = idsOf(c);
                if (!lookupIds.isEmpty()) {
                    ids.addAll(lookupIds);
                    return;
                }
            }
            n1ql.append(" WHERE ");
            condition(c, n1ql, params);
        });

        if (shouldCount) {
            return N1QLQuery.of(n1ql, params, ids);
        }

        if (!query.sorts().isEmpty()) {
            n1ql.append(" ORDER BY ");
            String order = query.sorts().stream()
                    .map(s -> identifierOf(s.property()) + " " + (s.isAscending() ? Direction.ASC : Direction.DESC))
                    .collect(Collectors.joining(", "));
            n1ql.append(order);
        }

        if (query.limit() > 0) {
            n1ql.append(" LIMIT ").append(query.limit());
        }

        if (query.skip() > 0) {
            n1ql.append(" OFFSET ").append(query.skip());
        }

        return N1QLQuery.of(n1ql, params, ids);
    }

    private String select() {
        if (shouldCount) {
            return "COUNT(*)";
        }
        String documents = query.columns().stream().map(this::identifierOf).collect(Collectors.joining(", "));
        if (documents.isBlank()) {
            return "*";
        }
        return documents;
    }

    private static boolean isIdLookup(CriteriaCondition condition) {
        return (condition.condition() == Condition.EQUALS || condition.condition() == Condition.IN)
                && EntityConverter.ID_FIELD.equals(condition.element().name());
    }

    private static List<String> idsOf(CriteriaCondition condition) {
        Element document = condition.element();
        if (condition.condition() == Condition.IN) {
            return document.get(new TypeReference<List<String>>() {
            });
        }
        return List.of(document.get(String.class));
    }

    private void condition(CriteriaCondition condition, StringBuilder n1ql, JsonObject params) {
        if (condition.isNative() || N1QLNativeFunction.isReference(condition)) {
            n1ql.append(N1QLNativeFunction.convert(condition, null, params));
            return;
        }
        Element document = condition.element();
        switch (condition.condition()) {
            case EQUALS:
                predicate(n1ql, " = ", document, params);
                return;
            case IN:
                predicate(n1ql, " IN ", document, params);
                return;
            case LESSER_THAN:
                predicate(n1ql, " < ", document, params);
                return;
            case GREATER_THAN:
                predicate(n1ql, " > ", document, params);
                return;
            case LESSER_EQUALS_THAN:
                predicate(n1ql, " <= ", document, params);
                return;
            case GREATER_EQUALS_THAN:
                predicate(n1ql, " >= ", document, params);
                return;
            case LIKE:
                predicate(n1ql, " LIKE ", document, params);
                return;
            case CONTAINS:
                predicate(n1ql, " LIKE ", Element.of(document.name(), StringMatch.CONTAINS.format(document.get(String.class))), params);
                return;
            case STARTS_WITH:
                predicate(n1ql, " LIKE ", Element.of(document.name(), StringMatch.STARTS_WITH.format(document.get(String.class))), params);
                return;
            case ENDS_WITH:
                predicate(n1ql, " LIKE ", Element.of(document.name(), StringMatch.ENDS_WITH.format(document.get(String.class))), params);
                return;
            case NOT:
                n1ql.append(" NOT (");
                condition(document.get(CriteriaCondition.class), n1ql, params);
                n1ql.append(")");
                return;
            case OR:
                appendCondition(n1ql, params, document.get(new TypeReference<>() {
                }), " OR ");
                return;
            case AND:
                appendCondition(n1ql, params, document.get(new TypeReference<>() {
                }), " AND ");
                return;
            case BETWEEN:
                predicateBetween(n1ql, params, document);
                return;
            default:
                throw new UnsupportedOperationException("There is not support condition for " + condition.condition());
        }
    }

    private void predicateBetween(StringBuilder n1ql, JsonObject params, Element document) {
        String name = identifierOf(document.name());

        List<Object> values = new ArrayList<>();
        ((Iterable<?>) document.get()).forEach(values::add);

        String param = nextParam(params);
        params.put(param, values.get(0));
        String param2 = nextParam(params);
        params.put(param2, values.get(1));
        n1ql.append(name).append(" BETWEEN ").append(param).append(" AND ").append(param2);
    }

    private void appendCondition(StringBuilder n1ql, JsonObject params,
                                 List<CriteriaCondition> conditions, String operator) {
        String separator = " ";
        for (CriteriaCondition child : conditions) {
            n1ql.append(separator);
            boolean grouped = child.condition() == Condition.AND || child.condition() == Condition.OR;
            if (grouped) {
                n1ql.append("(");
            }
            condition(child, n1ql, params);
            if (grouped) {
                n1ql.append(")");
            }
            separator = operator;
        }
    }

    private void predicate(StringBuilder n1ql,
                           String condition,
                           Element document,
                           JsonObject params) {
        String name = identifierOf(document.name());
        Object value = document.get();
        String param = nextParam(params);
        n1ql.append(name).append(condition).append(param);
        params.put(param, value);
    }

    private String identifierOf(String name) {
        return ' ' + quoteIdentifierPath(name) + ' ';
    }

    private String quoteIdentifierPath(String name) {
        return java.util.Arrays.stream(name.split("\\.", -1))
                .map(this::quoteIdentifier)
                .collect(Collectors.joining("."));
    }

    private String quoteIdentifier(String name) {
        return "`" + name.replace("`", "``") + "`";
    }

    private String nextParam(JsonObject params) {
        return "$p" + params.getNames().size();
    }

}