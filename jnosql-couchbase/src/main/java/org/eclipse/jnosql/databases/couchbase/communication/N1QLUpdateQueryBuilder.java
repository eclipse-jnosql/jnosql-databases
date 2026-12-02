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
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.TypeReference;
import org.eclipse.jnosql.communication.driver.ReferenceTokens;
import org.eclipse.jnosql.communication.driver.StringMatch;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.Element;
import org.eclipse.jnosql.communication.semistructured.UpdateQuery;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

record N1QLUpdateQueryBuilder(UpdateQuery query, String database, String scope) implements N1QLBuilder {

    N1QLUpdateQueryBuilder{
        Objects.requireNonNull(query.name(), "documentCollection is required");
        Objects.requireNonNull(query.sets(), "set operations are required");
        if (query.sets().isEmpty()){
            throw new IllegalArgumentException("UpdateQuery must have at least one set operation");
        }
        Objects.requireNonNull(database, "database is required");
        Objects.requireNonNull(scope, "scope is required");
    }

    @Override
    public N1QLQuery get() {
        var alias = "d";
        var n1ql = new StringBuilder();
        var params = JsonObject.create();
        n1ql.append("UPDATE ")
                .append(quoteIdentifier(database)).append(".")
                .append(quoteIdentifier(scope)).append(".")
                .append(quoteIdentifier(query.name()))
                .append(" AS ").append(alias);

        n1ql.append(" SET ");
        requireSafeAssignments(query.sets());
        var translator = N1QLNativeFunction.of(alias, params);
        String updates = query.sets().stream()
                .map(element -> {
                    String name =  identifierOf(alias, element.name());
                    var calculated = ReferenceTokens.calculated(element.value());
                    if (calculated.isPresent()) {
                        return name + " = " + translator.calculated(calculated.get());
                    }
                    Object value = element.get();
                    String param = nextParam(params);
                    params.put(param, value);
                    return name + " = " + param;
                })
                .collect(Collectors.joining(", "));
        n1ql.append(updates).append(' ');

        n1ql.append(" WHERE ");

        condition(query.where().orElseThrow(() -> new IllegalArgumentException("UpdateQuery must have a condition")),
                alias, n1ql, params);

        n1ql.append(" RETURNING ").append(alias).append(".*");

        return N1QLQuery.of(n1ql, params, Collections.emptyList());
    }

    // SET evaluation order is not specified, so an assignment must not read an attribute assigned by another one
    private static void requireSafeAssignments(List<Element> sets) {
        var targets = new HashSet<String>();
        boolean calculated = false;
        for (Element set : sets) {
            if (!targets.add(set.name())) {
                throw new UnsupportedOperationException("The Couchbase driver does not support assigning the field "
                        + set.name() + " more than once");
            }
            var content = ReferenceTokens.calculated(set.value());
            if (content.isEmpty() && ReferenceTokens.contains(set.value())) {
                throw new UnsupportedOperationException("The Couchbase driver does not support an attribute "
                        + "reference inside the collection assigned to " + set.name());
            }
            calculated |= content.isPresent();
        }
        if (!calculated) {
            return;
        }
        for (Element set : sets) {
            var content = ReferenceTokens.calculated(set.value());
            for (String attribute : N1QLNativeFunction.referencedAttributes(content.orElse(null))) {
                if (!attribute.equals(set.name()) && targets.contains(attribute)) {
                    throw new UnsupportedOperationException("The Couchbase driver does not support an assignment "
                            + "that reads the attribute " + attribute + " assigned by the same update");
                }
            }
        }
    }

    private void condition(CriteriaCondition condition, String alias, StringBuilder n1ql, JsonObject params) {
        if (condition.isNative() || N1QLNativeFunction.isReference(condition)) {
            n1ql.append(N1QLNativeFunction.convert(condition, alias, params));
            return;
        }
        Element document = condition.element();
        switch (condition.condition()) {
            case EQUALS:
                predicate(alias, n1ql, " = ", document, params);
                return;
            case IN:
                predicate(alias, n1ql, " IN ", document, params);
                return;
            case LESSER_THAN:
                predicate(alias, n1ql, " < ", document, params);
                return;
            case GREATER_THAN:
                predicate(alias, n1ql, " > ", document, params);
                return;
            case LESSER_EQUALS_THAN:
                predicate(alias, n1ql, " <= ", document, params);
                return;
            case GREATER_EQUALS_THAN:
                predicate(alias, n1ql, " >= ", document, params);
                return;
            case LIKE:
                predicate(alias, n1ql, " LIKE ", document, params);
                return;
            case CONTAINS:
                predicate(alias, n1ql, " LIKE ", Element.of(document.name(), StringMatch.CONTAINS.format(document.get(String.class))), params);
                return;
            case STARTS_WITH:
                predicate(alias, n1ql, " LIKE ", Element.of(document.name(), StringMatch.STARTS_WITH.format(document.get(String.class))), params);
                return;
            case ENDS_WITH:
                predicate(alias, n1ql, " LIKE ", Element.of(document.name(), StringMatch.ENDS_WITH.format(document.get(String.class))), params);
                return;
            case NOT:
                n1ql.append(" NOT (");
                condition(document.get(CriteriaCondition.class), alias, n1ql, params);
                n1ql.append(")");
                return;
            case OR:
                appendCondition(alias, n1ql, params, document.get(new TypeReference<>() {
                }), " OR ");
                return;
            case AND:
                appendCondition(alias, n1ql, params, document.get(new TypeReference<>() {
                }), " AND ");
                return;
            case BETWEEN:
                predicateBetween(alias, n1ql, params, document);
                return;
            default:
                throw new UnsupportedOperationException("There is not support condition for " + condition.condition());
        }
    }

    private void predicateBetween(String alias, StringBuilder n1ql, JsonObject params, Element document) {
        String name = identifierOf(alias, document.name());

        List<Object> values = new ArrayList<>();
        ((Iterable<?>) document.get()).forEach(values::add);

        String param = nextParam(params);
        params.put(param, values.get(0));
        String param2 = nextParam(params);
        params.put(param2, values.get(1));
        n1ql.append(name).append(" BETWEEN ").append(param).append(" AND ").append(param2);
    }

    private void appendCondition(String alias, StringBuilder n1ql, JsonObject params,
                                 List<CriteriaCondition> conditions,
                                 String operator) {
        String separator = " ";
        for (CriteriaCondition child : conditions) {
            n1ql.append(separator);
            boolean grouped = child.condition() == Condition.AND || child.condition() == Condition.OR;
            if (grouped) {
                n1ql.append("(");
            }
            condition(child, alias, n1ql, params);
            if (grouped) {
                n1ql.append(")");
            }
            separator = operator;
        }
    }

    private void predicate(String alias,
                           StringBuilder n1ql,
                           String condition,
                           Element document,
                           JsonObject params) {
        String name = identifierOf(alias,document.name());
        Object value = document.get();
        String param = nextParam(params);
        n1ql.append(name).append(condition).append(param);
        params.put(param, value);
    }

    private String identifierOf(String alias, String field) {
        return "%s.%s".formatted(alias, identifierOf(field));
    }

    private String identifierOf(String name) {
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