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
package org.eclipse.jnosql.databases.tinkerpop.communication;

import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.TextP;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversal;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.structure.Vertex;
import org.eclipse.jnosql.communication.Condition;
import org.eclipse.jnosql.communication.TypeReference;
import org.eclipse.jnosql.communication.ValueUtil;
import org.eclipse.jnosql.communication.semistructured.CriteriaCondition;
import org.eclipse.jnosql.communication.semistructured.Element;

import java.util.List;

final class TraversalExecutor {

    private TraversalExecutor() {
    }

    static GraphTraversal<Vertex, Vertex> getPredicate(CriteriaCondition condition) {
        if (condition.isNative() || TinkerpopNativeFunction.isReference(condition)) {
            return TinkerpopNativeFunction.convert(condition);
        }
        Condition operator = condition.condition();
        Element element = condition.element();
        String name = element.name();
        var value = ValueUtil.convert(element.value());

        switch (operator) {
            case EQUALS -> {
                return __.has(name, P.eq(value));
            }
            case LIKE -> {
                return  __.has(name, TextP.regex(LikeToRegex.INSTANCE.likeToRegex(value)));
            }
            case ENDS_WITH -> {
                return  __.has(name, TextP.endingWith(value == null ? "" : value.toString()));
            }
            case STARTS_WITH -> {
                return __.has(name, TextP.startingWith(value == null ? "" : value.toString()));
            }
            case CONTAINS -> {
                return __.has(name, TextP.containing(value == null ? "" : value.toString()));
            }
            case GREATER_THAN -> {
                return __.has(name, P.gt(value));
            }
            case GREATER_EQUALS_THAN -> {
                return __.has(name, P.gte(value));
            }
            case LESSER_THAN -> {
                return __.has(name, P.lt(value));
            }
            case LESSER_EQUALS_THAN -> {
                return __.has(name, P.lte(value));
            }
            case BETWEEN -> {
                List<Object> values = ValueUtil.convertToList(element.value());
                if(values.size() == 2) {
                    return __.has(name, P.between(values.get(0), values.get(1)));
                }
               throw new IllegalStateException("The between condition requires two parameters");
            }
            case IN -> {
                return __.has(name, P.within(ValueUtil.convertToList(element.value())));
            }
            case NOT -> {
                var notCondition = element.value().get(CriteriaCondition.class);
                return __.not(getPredicate(notCondition));
            }
            case AND -> {
                return __.and(childPredicates(condition, "AND"));
            }
            case OR -> {
                return __.or(childPredicates(condition, "OR"));
            }

            default ->
                    throw new UnsupportedOperationException("There is not support to the type " + operator + " in graph");
        }
    }

    @SuppressWarnings("unchecked")
    private static Traversal<?, ?>[] childPredicates(CriteriaCondition condition, String operator) {
        Traversal<?, ?>[] children = condition.element().value().get(new TypeReference<List<CriteriaCondition>>() {
                }).stream().map(TraversalExecutor::getPredicate)
                .toArray(Traversal[]::new);
        if (children.length == 0) {
            throw new UnsupportedOperationException("There is an inconsistency at the " + operator + " operator");
        }
        return children;
    }
}
