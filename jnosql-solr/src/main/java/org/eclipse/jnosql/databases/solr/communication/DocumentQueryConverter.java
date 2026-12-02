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

package org.eclipse.jnosql.databases.solr.communication;


import org.apache.solr.client.solrj.util.ClientUtils;
import org.eclipse.jnosql.communication.TypeReference;
import org.eclipse.jnosql.communication.driver.ReferenceTokens;
import org.eclipse.jnosql.communication.ValueUtil;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.DeleteQuery;
import org.eclipse.jnosql.communication.semistructured.Element;
import org.eclipse.jnosql.communication.semistructured.SelectQuery;

import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class DocumentQueryConverter {

    private static final String SELECT_ALL_QUERY = "_entity:";
    private static final Pattern FIELD = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]*");

    private DocumentQueryConverter() {
    }


    static String convert(SelectQuery query) {
        String rootCondition = entityCondition(query.name());
        return rootCondition + query.condition()
                .map(DocumentQueryConverter::group)
                .map(s -> " AND " + s).orElse("");
    }

    static String convert(DeleteQuery query) {
        String rootCondition = entityCondition(query.name());
        return rootCondition + query.condition()
                .map(DocumentQueryConverter::group)
                .map(s -> " AND " + s).orElse("");
    }

    private static String convert(CriteriaCondition condition) {
        if (condition.isNative()) {
            throw new UnsupportedOperationException(
                    "The Solr driver does not support native functions in a predicate: function queries are "
                    + "scoring and projection expressions that need frange or script-like local params, and Solr "
                    + "has no string functions for filtering");
        }
        if (ReferenceTokens.contains(condition.element().value())) {
            throw new UnsupportedOperationException("Attribute references in predicates are not supported in the Solr driver: "
                    + "a field query matches a stored value, and frange or script-like local params are not used");
        }
        Element document = condition.element();
        Object value = ValueUtil.convert(document.value());

        return switch (condition.condition()) {
            case EQUALS -> field(document.name()) + ':' + escape(value);
            case LIKE -> field(document.name()) + ':' + escapeLike(value);
            case GREATER_EQUALS_THAN, GREATER_THAN -> field(document.name()) + ":[" + escape(value) + " TO *]";
            case LESSER_EQUALS_THAN, LESSER_THAN -> field(document.name()) + ":[* TO " + escape(value) + "]";
            case IN -> {
                final String inConditions = ValueUtil.convertToList(document.value())
                        .stream()
                        .map(DocumentQueryConverter::escape).collect(Collectors.joining(" OR "));
                yield field(document.name()) + ":(" + inConditions + ')';
            }
            case NOT -> "(*:* AND NOT (" + convert(document.get(CriteriaCondition.class)) + "))";
            case AND -> join(condition, " AND ");
            case OR -> join(condition, " OR ");
            default -> throw new UnsupportedOperationException("The condition " + condition.condition()
                    + " is not supported from mongoDB diana driver");
        };
    }

    private static String join(CriteriaCondition condition, String operator) {
        return getDocumentConditions(condition).stream()
                .map(DocumentQueryConverter::group)
                .collect(Collectors.joining(operator));
    }

    private static String group(CriteriaCondition condition) {
        String converted = convert(condition);
        return switch (condition.condition()) {
            case AND, OR -> '(' + converted + ')';
            default -> converted;
        };
    }

    private static List<CriteriaCondition> getDocumentConditions(CriteriaCondition condition) {
        return condition.element().value().get(new TypeReference<>() {
        });
    }

    static String escape(Object value) {
        return ClientUtils.escapeQueryChars(String.valueOf(value));
    }

    static String entityCondition(String entity) {
        return SolrUtils.ENTITY + ':' + escape(entity);
    }

    private static String escapeLike(Object value) {
        return escape(value)
                .replace("\\*", "*")
                .replace("\\?", "?");
    }

    static String field(String name) {
        validateField(name);
        return ClientUtils.escapeQueryChars(name);
    }

    static String sortField(String name) {
        validateField(name);
        return name;
    }

    private static void validateField(String name) {
        if (!FIELD.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid Solr field name: " + name);
        }
    }

}
