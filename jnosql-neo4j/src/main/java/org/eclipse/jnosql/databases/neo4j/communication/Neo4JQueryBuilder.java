/*
 *
 *  Copyright (c) 2025 Contributors to the Eclipse Foundation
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
 *
 */
package org.eclipse.jnosql.databases.neo4j.communication;


import org.eclipse.jnosql.communication.CommunicationException;
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.TypeReference;
import org.eclipse.jnosql.communication.driver.ReferenceTokens;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.DeleteQuery;
import org.eclipse.jnosql.communication.semistructured.Element;
import org.eclipse.jnosql.communication.semistructured.SelectQuery;
import org.eclipse.jnosql.communication.semistructured.UpdateQuery;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

enum Neo4JQueryBuilder {

    INSTANCE;

    private static final String INTERNAL_ID = "_id";
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    String buildQuery(DeleteQuery query, Map<String, Object> parameters) {
        StringBuilder cypher = buildCypher(query.name(), query.condition(), parameters);

        List<String> columns = query.columns();
        if (!columns.isEmpty()) {
            cypher.append(" SET ");
            cypher.append(columns.stream()
                    .map(this::translateField)
                    .map(col -> col + " = NULL")
                    .collect(Collectors.joining(", ")));
        } else {
            cypher.append(" DELETE e");
        }

        return cypher.toString();
    }

    String buildQuery(SelectQuery query, Map<String, Object> parameters) {
        StringBuilder cypher = buildCypher(query.name(), query.condition(), parameters);

        if (!query.sorts().isEmpty()) {
            cypher.append(" ORDER BY ");
            cypher.append(query.sorts().stream()
                    .map(sort -> translateField(sort.property()) + (sort.isAscending() ? " ASC" : " DESC"))
                    .collect(Collectors.joining(", ")));
        }
        if (query.skip() > 0) {
            cypher.append(" SKIP ").append(query.skip());
        }

        if (query.limit() > 0) {
            cypher.append(" LIMIT ").append(query.limit());
        }

        cypher.append(" RETURN ");
        List<String> columns = query.columns();
        if (columns.isEmpty()) {
            cypher.append("e");
        } else {
            cypher.append(columns.stream()
                    .map(this::translateField)
                    .collect(Collectors.joining(", ")));
        }

        return cypher.toString();
    }

    String buildCountQuery(SelectQuery query, Map<String, Object> parameters) {
        StringBuilder cypher = buildCypher(query.name(), query.condition(), parameters);
        cypher.append(" RETURN COUNT(e) as count");
        return cypher.toString();
    }

    String buildQuery(UpdateQuery query, Map<String, Object> parameters) {
        StringBuilder cypher = buildCypher(query.name(), query.condition(), parameters);

        List<Element> elements = query.set();
        if (elements.isEmpty()) {
            throw new CommunicationException("At least one element is required to update");
        }

        var assignments = assignments(elements, parameters);
        cypher.append(" SET ").append(String.join(", ", assignments)).append(" RETURN e");
        return cypher.toString();
    }

    // every assignment is rendered before the statement exists, so a rejection never reaches the database
    private List<String> assignments(List<Element> elements, Map<String, Object> parameters) {
        var targets = new java.util.HashSet<String>();
        for (Element element : elements) {
            if (!targets.add(translateField(element.name()))) {
                throw new UnsupportedOperationException("The Neo4j driver does not support assigning the attribute "
                        + element.name() + " more than once in an update");
            }
        }
        var rendered = new java.util.ArrayList<String>();
        for (Element element : elements) {
            String field = translateField(element.name());
            var calculated = ReferenceTokens.calculated(element.value());
            if (calculated.isPresent()) {
                rendered.add(field + " = " + calculatedExpression(field, calculated.get(), targets, parameters));
            } else if (ReferenceTokens.contains(element.value())) {
                throw new UnsupportedOperationException("The Neo4j driver does not support an attribute reference "
                        + "inside a collection assignment");
            } else {
                String paramName = nextParameter(element.name().replace(".", "_"), parameters);
                parameters.put(paramName, element.get());
                rendered.add(field + " = $" + paramName);
            }
        }
        return rendered;
    }

    // a SET item that reads an attribute assigned by another item has no portable order of evaluation
    private String calculatedExpression(String field, Object calculated, java.util.Set<String> targets,
                                        Map<String, Object> parameters) {
        return Neo4JNativeFunction.assignment(calculated, name -> {
            var property = translateField(name);
            if (!property.equals(field) && targets.contains(property)) {
                throw new UnsupportedOperationException("The Neo4j driver does not support an assignment that reads "
                        + name + " while another assignment of the same update writes it");
            }
            return property;
        }, value -> bind("nf", value, parameters));
    }

    private String bind(String preferred, Object value, Map<String, Object> parameters) {
        String name = nextParameter(preferred, parameters);
        parameters.put(name, value);
        return "$" + name;
    }

    private StringBuilder buildCypher(String entityName,
                                      Optional<CriteriaCondition> condition,
                                      Map<String, Object> parameters) {
        StringBuilder cypher = new StringBuilder("MATCH (e:");
        cypher.append(identifier(entityName)).append(")");
        condition.ifPresent(c -> {
            cypher.append(" WHERE ");
            createWhereClause(cypher, c, parameters);
        });
        return cypher;
    }

    private void createWhereClause(StringBuilder cypher, CriteriaCondition condition, Map<String, Object> parameters) {
        if (condition.isNative() || Neo4JNativeFunction.isReference(condition)) {
            cypher.append(Neo4JNativeFunction.convert(condition, this::translateField,
                    value -> bind("nf", value, parameters)));
            return;
        }
        Element element = condition.element();
        String fieldName = element.name();
        String queryField = translateField(fieldName);

        switch (condition.condition()) {
            case EQUALS:
            case GREATER_THAN:
            case GREATER_EQUALS_THAN:
            case LESSER_THAN:
            case LESSER_EQUALS_THAN:
            case LIKE:
            case STARTS_WITH:
            case ENDS_WITH:
            case CONTAINS:
            case IN:
                String paramName = nextParameter(INTERNAL_ID.equals(fieldName) ? "id" : fieldName.replace(".", "_"),
                        parameters);
                parameters.put(paramName, value(element.get(), condition.condition()));
                cypher.append(queryField).append(" ")
                        .append(getConditionOperator(condition.condition()))
                        .append(" $").append(paramName);
                break;
            case NOT:
                cypher.append("NOT (");
                createWhereClause(cypher, element.get(CriteriaCondition.class), parameters);
                cypher.append(")");
                break;
            case AND:
            case OR:
                cypher.append("(");
                List<CriteriaCondition> conditions = element.get(new TypeReference<>() {});
                for (int index = 0; index < conditions.size(); index++) {
                    if (index > 0) {
                        cypher.append(" ").append(getConditionOperator(condition.condition())).append(" ");
                    }
                    createWhereClause(cypher, conditions.get(index), parameters);
                }
                cypher.append(")");
                break;
            default:
                throw new CommunicationException("Unsupported condition: " + condition.condition());
        }
    }

    private Object value(Object value, Condition condition) {
        if (Condition.LIKE.equals(condition)) {
            return LikeToCypherRegex.INSTANCE.toCypherRegex(value.toString());
        }
        return value;
    }
    private String translateField(String field) {
        if (INTERNAL_ID.equals(field)) {
            return "elementId(e)";
        }
        if (field.startsWith("e.")) {
            field = field.substring(2);
        }
        return "e." + java.util.Arrays.stream(field.split("\\.", -1))
                .map(this::identifier)
                .collect(Collectors.joining("."));
    }

    String identifier(String value) {
        if (!IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid Cypher identifier: " + value);
        }
        return value;
    }

    private String nextParameter(String preferredName, Map<String, Object> parameters) {
        String name = preferredName;
        int index = 1;
        while (parameters.containsKey(name)) {
            name = preferredName + "_" + index++;
        }
        return name;
    }

    private String getConditionOperator(Condition condition) {
        return switch (condition) {
            case EQUALS -> "=";
            case GREATER_THAN -> ">";
            case GREATER_EQUALS_THAN -> ">=";
            case LESSER_THAN -> "<";
            case LESSER_EQUALS_THAN -> "<=";
            case LIKE -> "=~";
            case IN -> "IN";
            case AND -> "AND";
            case OR -> "OR";
            case STARTS_WITH -> "STARTS WITH";
            case ENDS_WITH -> "ENDS WITH";
            case CONTAINS -> "CONTAINS";
            default -> throw new CommunicationException("Unsupported operator: " + condition);
        };
    }
}
