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
 *   Michele Rastelli
 *   Maximillian Arruda
 */
package org.eclipse.jnosql.databases.arangodb.communication;

import jakarta.data.Direction;
import jakarta.data.Sort;
import org.eclipse.jnosql.communication.TypeReference;
import org.eclipse.jnosql.communication.ValueUtil;
import org.eclipse.jnosql.communication.driver.ReferenceTokens;
import org.eclipse.jnosql.communication.driver.StringMatch;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.DeleteQuery;
import org.eclipse.jnosql.communication.semistructured.Element;
import org.eclipse.jnosql.communication.semistructured.SelectQuery;
import org.eclipse.jnosql.communication.semistructured.UpdateQuery;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

final class QueryAQLConverter {

    private static final String FILTER = " FILTER ";
    private static final String LIMIT = " LIMIT ";
    private static final String IN = " IN ";
    private static final String SORT = " SORT ";
    private static final String REMOVE = " REMOVE ";
    private static final String RETURN = " RETURN ";
    private static final String SEPARATOR = " ";
    private static final String START_EXPRESSION = "(";
    private static final String END_EXPRESSION = ")";
    private static final String AND = " AND ";
    private static final String OR = " OR ";
    private static final String EQUALS = " == ";
    private static final String GREATER_EQUALS_THAN = " >= ";
    private static final String GREATER_THAN = " > ";
    private static final String LESSER_THAN = " < ";
    private static final String LESSER_EQUALS_THAN = " <= ";
    private static final String LIKE = " LIKE ";
    private static final String NOT = " NOT ";
    private static final char PARAM_APPENDER = '@';
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private QueryAQLConverter() {
    }

    public static AQLQueryResult delete(DeleteQuery query) throws NullPointerException {

        return convert(query.name(),
                query.condition().orElse(null),
                Collections.emptyList(),
                0L,
                0L,
                QueryAQLConverter::onDelete);
    }

    public static AQLQueryResult select(SelectQuery query) throws NullPointerException {

        return convert(query.name(),
                query.condition().orElse(null),
                query.sorts(),
                query.skip(),
                query.limit(),
                QueryAQLConverter::onSelect);

    }

    public static AQLQueryResult count(SelectQuery query) throws NullPointerException {

        AQLQueryResult q = convert(query.name(),
                query.condition().orElse(null),
                Collections.emptyList(),
                0L,
                0L,
                QueryAQLConverter::onSelect);

        StringBuilder aql = new StringBuilder();

        aql.append("RETURN LENGTH(")
                .append(q.query())
                .append(")");
        return new AQLQueryResult(aql.toString(), q.values());
    }

    public static AQLQueryResult update(UpdateQuery query) throws NullPointerException {
        return convert(query.name(),
                query.condition().orElse(null),
                Collections.emptyList(),
                0L,
                0L,
                onUpdate(query));

    }

    private static ConclusionFunction onUpdate(UpdateQuery query) {
        return (alias, aql, params, documentCollection) -> {
            StringBuilder updatePart = new StringBuilder();
            updatePart.append(" UPDATE ").append(alias)
                    .append(" WITH { ");
            if (query.set() == null || query.set().isEmpty()) {
                throw new IllegalArgumentException("At least one element is required to update");
            }
            String separator = "";
            var targets = new HashSet<String>();
            for (Element element : query.sets()) {
                if (!targets.add(element.name())) {
                    throw new UnsupportedOperationException("The ArangoDB driver does not support more than one "
                            + "assignment to " + element.name());
                }
                updatePart.append(separator)
                        .append(identifier(element.name()))
                        .append(": ");
                var calculated = ReferenceTokens.calculated(element.value());
                if (calculated.isPresent()) {
                    updatePart.append(ArangoNativeFunction.assignment(calculated.get(), alias, params));
                } else if (ReferenceTokens.contains(element.value())) {
                    throw new UnsupportedOperationException("The ArangoDB driver does not support an attribute "
                            + "reference inside a collection");
                } else {
                    String nameParam = getNameParam(element.name(), params);
                    updatePart.append(PARAM_APPENDER).append(nameParam);
                    params.put(nameParam, ValueUtil.convert(element.value(), ArangoDBValueWriteDecorator.ARANGO_DB_VALUE_WRITER));
                }
                separator = ", ";
            }
            updatePart.append(" } IN ")
                    .append(documentCollection);
            aql.append(updatePart)
                    .append(RETURN).append(" NEW");
        };
    }

    private static void onDelete(char alias, StringBuilder aql, Map<String, Object> params, String documentCollection) {
        aql.append(REMOVE)
                .append(alias)
                .append(IN)
                .append(documentCollection);
    }

    private static void onSelect(char alias, StringBuilder aql, Map<String, Object> params, String documentCollection) {
        aql.append(RETURN)
                .append(alias);
    }

    interface ConclusionFunction {
        void apply(char alias, StringBuilder aql, Map<String, Object> params, String documentCollection);
    }

    private static AQLQueryResult convert(String documentCollection,
                                          CriteriaCondition documentCondition,
                                          List<Sort<?>> sorts,
                                          long firstResult,
                                          long maxResult,
                                          ConclusionFunction conclusion) {
        StringBuilder aql = new StringBuilder();
        Map<String, Object> params = new HashMap<>();
        validateIdentifier(documentCollection);
        char entity = Character.toLowerCase(documentCollection.charAt(0));
        aql.append("FOR ").append(entity).append(IN).append(documentCollection);

        Optional.ofNullable(documentCondition).ifPresent(condition -> {
            aql.append(FILTER);
            definesCondition(condition, aql, params, entity);
        });
        if (!sorts.isEmpty()) {
            sort(sorts, aql, entity);
        }

        if (firstResult > 0 && maxResult > 0) {
            aql.append(LIMIT).append(firstResult)
                    .append(", ").append(maxResult);
        } else if (maxResult > 0) {
            aql.append(LIMIT).append(maxResult);
        } else if (firstResult > 0) {
            aql.append(LIMIT).append(firstResult).append(", null");
        }
        conclusion.apply(entity, aql, params, documentCollection);
        return new AQLQueryResult(aql.toString(), params);
    }

    private static void sort(List<Sort<?>> sorts, StringBuilder aql, char entity) {
        aql.append(SORT);
        String separator = SEPARATOR;
        for (Sort<?> sort : sorts) {
            aql.append(separator)
                    .append(entity).append('.')
                    .append(identifier(sort.property()))
                    .append(SEPARATOR).append(sort.isAscending() ? Direction.ASC : Direction.DESC);
            separator = " , ";
        }
    }

    private static void definesCondition(CriteriaCondition condition,
                                         StringBuilder aql,
                                         Map<String, Object> params,
                                         char entity) {

        if (condition.isNative() || ArangoNativeFunction.isReference(condition)) {
            aql.append(ArangoNativeFunction.convert(condition, entity, params));
            return;
        }
        Element document = condition.element();
        switch (condition.condition()) {
            case IN:
                appendCondition(aql, params, entity, document, IN);
                return;
            case EQUALS:
                appendCondition(aql, params, entity, document, EQUALS);
                return;
            case GREATER_EQUALS_THAN:
                appendCondition(aql, params, entity, document, GREATER_EQUALS_THAN);
                return;
            case GREATER_THAN:
                appendCondition(aql, params, entity, document, GREATER_THAN);
                return;
            case LESSER_THAN:
                appendCondition(aql, params, entity, document, LESSER_THAN);
                return;
            case LESSER_EQUALS_THAN:
                appendCondition(aql, params, entity, document, LESSER_EQUALS_THAN);
                return;
            case LIKE:
                appendCondition(aql, params, entity, document, LIKE);
                return;
            case CONTAINS:
                appendCondition(aql, params, entity, Element.of(document.name(), StringMatch.CONTAINS.format(document.get(String.class))), LIKE);
                return;
            case STARTS_WITH:
                appendCondition(aql, params, entity, Element.of(document.name(), StringMatch.STARTS_WITH.format(document.get(String.class))), LIKE);
                return;
            case ENDS_WITH:
                appendCondition(aql, params, entity, Element.of(document.name(), StringMatch.ENDS_WITH.format(document.get(String.class))), LIKE);
                return;
            case AND:
                appendGroup(condition, aql, params, entity, AND);
                return;
            case OR:
                appendGroup(condition, aql, params, entity, OR);
                return;
            case NOT:
                CriteriaCondition documentCondition = document.get(CriteriaCondition.class);
                aql.append(NOT).append(START_EXPRESSION);
                definesCondition(documentCondition, aql, params, entity);
                aql.append(END_EXPRESSION);
                return;
            case BETWEEN:
                List<Object> betweenList = ValueUtil.convertToList(document.value(), ArangoDBValueWriteDecorator.ARANGO_DB_VALUE_WRITER);
                appendCondition(aql, params, entity, Element.of(document.name(), betweenList.get(0)), GREATER_EQUALS_THAN);
                aql.append(AND);
                appendCondition(aql, params, entity, Element.of(document.name(), betweenList.get(1)), LESSER_EQUALS_THAN);
                return;
            default:
                throw new IllegalArgumentException("The condition does not support in AQL: " + condition.condition());
        }
    }

    private static void appendGroup(CriteriaCondition condition, StringBuilder aql, Map<String, Object> params,
                                    char entity, String operator) {
        String separator = "";
        for (CriteriaCondition child : condition.element().get(new TypeReference<List<CriteriaCondition>>() {
        })) {
            aql.append(separator);
            boolean grouped = isCompound(child);
            if (grouped) {
                aql.append(START_EXPRESSION);
            }
            definesCondition(child, aql, params, entity);
            if (grouped) {
                aql.append(END_EXPRESSION);
            }
            separator = operator;
        }
    }

    private static boolean isCompound(CriteriaCondition condition) {
        return switch (condition.condition()) {
            case AND, OR, BETWEEN -> true;
            default -> false;
        };
    }

    private static void appendCondition(StringBuilder aql, Map<String, Object> params,
                                        char entity, Element document, String condition) {
        String nameParam = getNameParam(document.name(), params);
        aql.append(SEPARATOR).append(entity).append('.').append(identifier(document.name()))
                .append(condition).append(PARAM_APPENDER).append(nameParam);
        if (IN.equals(condition)) {
            params.put(nameParam, ValueUtil.convertToList(document.value(), ArangoDBValueWriteDecorator.ARANGO_DB_VALUE_WRITER));
        } else {
            params.put(nameParam, ValueUtil.convert(document.value(), ArangoDBValueWriteDecorator.ARANGO_DB_VALUE_WRITER));
        }
    }

    private static String getNameParam(String name, Map<String, Object> params) {
        String parameter = getNameParam(name);

        String paramName = parameter;
        int counter = 1;
        while (params.containsKey(paramName)) {
            paramName = parameter + '_' + counter++;
        }

        return paramName;
    }

    private static String getNameParam(String name) {
        if ('_' == name.charAt(0)) {
            return name.substring(1);
        }
        return name;
    }

    static String identifier(String name) {
        for (String part : name.split("\\.", -1)) {
            validateIdentifier(part);
        }
        return name;
    }

    static void validateIdentifier(String name) {
        if (!IDENTIFIER.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid AQL identifier: " + name);
        }
    }


}
