/*
 *  Copyright (c) 2024 Contributors to the Eclipse Foundation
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
package org.eclipse.jnosql.databases.oracle.communication;

import oracle.nosql.driver.values.FieldValue;
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.TypeReference;
import org.eclipse.jnosql.communication.ValueUtil;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.Element;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.function.Supplier;

import static org.eclipse.jnosql.databases.oracle.communication.TableCreationConfiguration.ID_FIELD;
import static org.eclipse.jnosql.databases.oracle.communication.TableCreationConfiguration.JSON_FIELD;

abstract class AbstractQueryBuilder implements Supplier<OracleQuery> {

    static final int ORIGIN = 0;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private final String table;
    private final String entityName;

    AbstractQueryBuilder(String table, String entityName) {
        this.table = validateIdentifierPath(table);
        this.entityName = entityName;
    }

    protected void condition(CriteriaCondition condition, StringBuilder query, List<FieldValue> params, List<String> ids, boolean forCount) {
        condition(condition, query, params, ids, forCount, true);
    }

    protected void condition(CriteriaCondition condition, StringBuilder query, List<FieldValue> params,
                             List<String> ids, boolean forCount, boolean allowIdFastPath) {
        if (condition.isNative() || OracleNativeFunction.isReference(condition)) {
            query.append(OracleNativeFunction.convert(condition, table, params));
            return;
        }
        var document = condition.element();
        switch (condition.condition()) {
            case EQUALS:
                if (document.value().isNull()) {
                    predicateNull(query, document, false);
                } else if (!forCount && allowIdFastPath && document.name().equals(DefaultOracleNoSQLDocumentManager.ID)) {
                    ids.add(document.get(String.class));
                } else {
                    predicate(query, " = ", document, params);
                }
                return;
            case IN:
                if (!forCount && allowIdFastPath && document.name().equals(DefaultOracleNoSQLDocumentManager.ID)) {
                    ids.addAll(document.get(new TypeReference<List<String>>() {
                    }));
                } else {
                    predicateIn(query, document, params);
                }
                return;
            case LESSER_THAN:
                predicateRelational(query, " < ", document, params);
                return;
            case GREATER_THAN:
                predicateRelational(query, " > ", document, params);
                return;
            case LESSER_EQUALS_THAN:
                predicateRelational(query, " <= ", document, params);
                return;
            case GREATER_EQUALS_THAN:
                predicateRelational(query, " >= ", document, params);
                return;
            case LIKE:
                predicateLike(query, document, params);
                return;
            case CONTAINS:
                predicateContains(query, document, params);
                return;
            case STARTS_WITH:
                predicateStartsWith(query, document, params);
                return;
            case ENDS_WITH:
                predicateEndsWith(query, document, params);
                return;
            case NOT: {
                var negated = document.get(CriteriaCondition.class);
                if (!negated.isNative() && negated.condition() == Condition.EQUALS
                        && negated.element().value().isNull()) {
                    predicateNull(query, negated.element(), true);
                } else {
                    query.append(" NOT ");
                    condition(negated, query, params, ids, forCount, allowIdFastPath);
                }
                return;
            }
            case OR:
                query.append("(");
                appendCondition(query, params, document.get(new TypeReference<>() {
                }), " OR ", ids, forCount, allowIdFastPath);
                query.append(")");
                return;
            case AND:
                query.append("(");
                appendCondition(query, params, document.get(new TypeReference<>() {
                }), " AND ", ids, forCount, allowIdFastPath);
                query.append(")");
                return;
            case BETWEEN:
                predicateBetween(query, params, document);
                return;
            case IGNORE_CASE:
                predicateIgnoreCase(query, params, document.get(CriteriaCondition.class));
                return;
            default:
                throw new UnsupportedOperationException("There is not support condition for " + condition.condition());
        }
    }

    private void predicateIgnoreCase(StringBuilder query, List<FieldValue> params, CriteriaCondition condition) {
        if (condition.isNative() || OracleNativeFunction.isReference(condition)) {
            throw new UnsupportedOperationException("The Oracle NoSQL driver does not support a native function "
                    + "in an ignore case predicate");
        }
        var document = condition.element();
        switch (condition.condition()) {
            case EQUALS:
                predicateIgnoreCase(query, " = ", document, params);
                return;
            case BETWEEN:
                predicateBetweenIgnoreCase(query, params, document);
                return;
            default:
                throw new UnsupportedOperationException("There is not support condition for IGNORE_CASE "
                        + condition.condition());
        }
    }

    /**
     * Only a standalone id equality or id IN may bypass the query and load by key. Inside an
     * AND, OR or NOT the id is a regular predicate, because loading by key would ignore the
     * surrounding conditions.
     */
    protected boolean isIdLookup(CriteriaCondition condition) {
        if (condition.isNative() || OracleNativeFunction.isReference(condition)) {
            return false;
        }
        var document = condition.element();
        if (!document.name().equals(DefaultOracleNoSQLDocumentManager.ID)) {
            return false;
        }
        return switch (condition.condition()) {
            case EQUALS -> !document.value().isNull();
            case IN -> !document.get(new TypeReference<List<String>>() {
            }).isEmpty();
            default -> false;
        };
    }

    protected void predicateBetween(StringBuilder query,List<FieldValue> params, Element document) {
        String name = relationalIdentifierOf(document.name());

        List<Object> values = ValueUtil.convertToList(document.value());

        query.append(name).append(" BETWEEN ? AND ? ");
        FieldValue fieldValue = FieldValueConverter.INSTANCE.of(values.get(ORIGIN));
        FieldValue fieldValue2 = FieldValueConverter.INSTANCE.of(values.get(1));
        params.add(fieldValue);
        params.add(fieldValue2);
    }

    protected void predicateIn(StringBuilder query,
                               Element document,
                               List<FieldValue> params) {
        String name = identifierOf(document.name());
        Object value = sqlValuesOf(document);
        FieldValue fieldValue = FieldValueConverter.INSTANCE.of(value);
        query.append(name).append(" IN ?[] ");
        params.add(fieldValue);
    }

    private void predicateBetweenIgnoreCase(StringBuilder query, List<FieldValue> params, Element document) {
        String name = relationalIdentifierOf(document.name());

        List<Object> values = ValueUtil.convertToList(document.value());

        query.append("lower(").append(name).append(") BETWEEN ? AND ? ");
        params.add(FieldValueConverter.INSTANCE.of(lowerCaseString(values.get(ORIGIN))));
        params.add(FieldValueConverter.INSTANCE.of(lowerCaseString(values.get(1))));
    }

    protected void appendCondition(StringBuilder query, List<FieldValue> params,
                                 List<CriteriaCondition> conditions,
                                 String condition, List<String> ids, boolean forCount) {
        appendCondition(query, params, conditions, condition, ids, forCount, true);
    }

    protected void appendCondition(StringBuilder query, List<FieldValue> params,
                                 List<CriteriaCondition> conditions,
                                 String condition, List<String> ids, boolean forCount, boolean allowIdFastPath) {
        for (int index = ORIGIN; index < conditions.size(); index++) {
            if (index > ORIGIN) {
                query.append(condition);
            }
            condition(conditions.get(index), query, params, ids, forCount, allowIdFastPath);
        }
    }

    protected void predicate(StringBuilder query,
                           String condition,
                           Element document,
                           List<FieldValue> params) {
        String name = identifierOf(document.name());
        Object value = sqlValueOf(document);
        FieldValue fieldValue = FieldValueConverter.INSTANCE.of(value);
        if(fieldValue.isArray()){
            query.append(name).append(condition).append(" ?[] ");
        } else {
            query.append(name).append(condition).append(" ? ");
        }
        params.add(fieldValue);
    }

    private void predicateNull(StringBuilder query, Element document, boolean negated) {
        String identifier = identifierOf(document.name()).trim();
        if (DefaultOracleNoSQLDocumentManager.ID.equals(document.name())) {
            query.append(identifier).append(negated ? " IS NOT NULL " : " IS NULL ");
            return;
        }

        // A JSON path can be explicitly JSON null, missing, or SQL null through a null parent.
        if (negated) {
            query.append('(').append(identifier).append(" != null AND EXISTS ")
                    .append(identifier).append(" AND ")
                    .append(identifier).append(" IS NOT NULL) ");
        } else {
            query.append('(').append(identifier).append(" = null OR NOT EXISTS ")
                    .append(identifier).append(" OR ")
                    .append(identifier).append(" IS NULL) ");
        }
    }

    private void predicateIgnoreCase(StringBuilder query,
                                     String condition,
                                     Element document,
                                     List<FieldValue> params) {
        String name = identifierOf(document.name());
        Object value = lowerCaseString(sqlValueOf(document));
        FieldValue fieldValue = FieldValueConverter.INSTANCE.of(value);
        query.append("lower(").append(name).append(")").append(condition).append(" ? ");
        params.add(fieldValue);
    }

    private Object lowerCaseString(Object value) {
        if (value instanceof String string) {
            return string.toLowerCase(Locale.ROOT);
        }
        return value;
    }

    private void predicateRelational(StringBuilder query,
                                     String condition,
                                     Element document,
                                     List<FieldValue> params) {
        String name = relationalIdentifierOf(document.name());
        Object value = ValueUtil.convert(document.value());
        FieldValue fieldValue = FieldValueConverter.INSTANCE.of(value);
        query.append(name).append(condition).append(" ? ");
        params.add(fieldValue);
    }

    protected void predicateLike(StringBuilder query,
                                 Element document,
                                 List<FieldValue> params) {
        String name = relationalIdentifierOf(document.name());
        Object value = OracleNoSqlLikeConverter.INSTANCE.convert(document.get());
        predicateRegex(query, params, name, value);
    }

    protected void predicateStartsWith(StringBuilder query,
                                       Element document,
                                       List<FieldValue> params) {
        String name = relationalIdentifierOf(document.name());
        var value = document.get() == null ? "" : document.get(String.class);
        predicateRegex(query, params, name, OracleNoSqlLikeConverter.INSTANCE.startsWith(value));
    }

    protected void predicateEndsWith(StringBuilder query,
                                     Element document,
                                     List<FieldValue> params) {
        String name = relationalIdentifierOf(document.name());
        var value = document.get() == null ? "" : document.get(String.class);
        predicateRegex(query, params, name, OracleNoSqlLikeConverter.INSTANCE.endsWith(value));
    }

    protected void predicateContains(StringBuilder query,
                                     Element document,
                                     List<FieldValue> params) {
        String name = relationalIdentifierOf(document.name());
        var value = document.get() == null ? "" : document.get(String.class);
        predicateRegex(query, params, name, OracleNoSqlLikeConverter.INSTANCE.contains(value));
    }

    private void predicateRegex(StringBuilder query, List<FieldValue> params, String name, Object value) {
        query.append("regex_like(").append(name).append(", ?)");
        params.add(FieldValueConverter.INSTANCE.of(value));
    }

    protected String identifierOf(String name) {
        if (DefaultOracleNoSQLDocumentManager.ID.equals(name)) {
            return ' ' + table + "." + ID_FIELD + ' ';
        }
        return relationalIdentifierOf(name);
    }

    protected String sortIdentifierOf(String name) {
        return relationalIdentifierOf(name);
    }

    private String relationalIdentifierOf(String name) {
        String field = validateIdentifier(name);
        return ' ' + table + "." + JSON_FIELD + "." + field + ' ';
    }

    private String validateIdentifier(String name) {
        return DefaultOracleNoSQLDocumentManager.ID.equals(name)
                ? '"' + name + '"'
                : validateIdentifierPath(name);
    }

    static String validateIdentifierPath(String name) {
        for (String part : name.split("\\.", -1)) {
            if (!IDENTIFIER.matcher(part).matches()) {
                throw new IllegalArgumentException("Invalid Oracle NoSQL identifier: " + name);
            }
        }
        return name;
    }

    private Object sqlValueOf(Element document) {
        Object value = ValueUtil.convert(document.value());
        if (!DefaultOracleNoSQLDocumentManager.ID.equals(document.name())) {
            return value;
        }

        if (value instanceof Iterable<?> iterable) {
            List<String> ids = new ArrayList<>();
            iterable.forEach(id -> ids.add(generateId(String.valueOf(id))));
            return ids;
        }
        return generateId(String.valueOf(value));
    }

    private Object sqlValuesOf(Element document) {
        List<Object> values = ValueUtil.convertToList(document.value());
        if (!DefaultOracleNoSQLDocumentManager.ID.equals(document.name())) {
            return values;
        }

        return values.stream()
                .map(value -> generateId(String.valueOf(value)))
                .toList();
    }

    private String generateId(String id) {
        if (id.contains(":")) {
            return id;
        }
        return entityName + ":" + id;
    }

    protected FieldValue entityCondition(StringBuilder query, String tableName) {
        query.append(" WHERE ").append(table).append(".entity= ?");
        return FieldValueConverter.INSTANCE.of(tableName);
    }
}
